"""Risk-only primitives for the isolated Bybit USDT perpetual PAPER engine.

This module never submits exchange orders. Liquidation is an estimate and must
be checked against Bybit's instrument-specific risk tier before a trade plan
can be marked executable.
"""
from __future__ import annotations

from dataclasses import asdict, dataclass
from math import isfinite
from typing import Optional

from fastapi import APIRouter, HTTPException
from pydantic import BaseModel, Field

router = APIRouter()

FEE_RATE_PER_SIDE = 0.00055
DEFAULT_DEPOSIT = 10_000.0
RISK_PER_TRADE_PCT = 0.01
PORTFOLIO_RISK_CAP_PCT = 0.05
MARGIN_PER_POSITION_CAP = 500.0
PORTFOLIO_MARGIN_CAP_PCT = 0.80
MAX_POSITIONS = 20
MAX_LEVERAGE = 5
MIN_STOP_PCT = 0.02
MAX_STOP_PCT = 0.10
SLIPPAGE_ROUND_TRIP_RESERVE = 0.001


@dataclass(frozen=True)
class RiskPlan:
    accepted: bool
    reason: str
    entry_price: float
    stop_price: float
    take_profit_price: float
    stop_distance_pct: float
    leverage: int
    notional_usdt: float
    margin_usdt: float
    estimated_loss_at_stop_usdt: float
    estimated_entry_exit_fees_usdt: float
    slippage_reserve_usdt: float
    portfolio_risk_after_usdt: float
    portfolio_margin_after_usdt: float
    estimated_liquidation_price: Optional[float]
    liquidation_check: str

    def to_dict(self) -> dict:
        return asdict(self)


def _finite_positive(value: float) -> bool:
    return isfinite(value) and value > 0.0


def build_risk_plan(
    *,
    entry_price: float,
    stop_price: float,
    atr: float,
    deposit_usdt: float = DEFAULT_DEPOSIT,
    open_risk_usdt: float = 0.0,
    open_margin_usdt: float = 0.0,
    open_positions: int = 0,
    maintenance_margin_rate: Optional[float] = None,
    fee_rate_per_side: float = FEE_RATE_PER_SIDE,
    slippage_round_trip: float = SLIPPAGE_ROUND_TRIP_RESERVE,
) -> RiskPlan:
    """Size a LONG paper position under per-trade and portfolio risk limits.

    maintenance_margin_rate must come from the symbol's current Bybit risk tier.
    The liquidation formula here is a conservative screening estimate, not an
    exchange guarantee; a later execution gate must validate the actual tier.
    """
    def reject(reason: str, distance: float = 0.0) -> RiskPlan:
        return RiskPlan(False, reason, entry_price, stop_price, 0.0, distance,
                        0, 0.0, 0.0, 0.0, 0.0, 0.0,
                        open_risk_usdt, open_margin_usdt, None, "NOT_CHECKED")

    if not all(_finite_positive(x) for x in (entry_price, stop_price, atr, deposit_usdt)):
        return reject("Некорректная цена, ATR или депозит")
    if stop_price >= entry_price:
        return reject("Для LONG стоп должен быть ниже цены входа")
    if open_risk_usdt < 0 or open_margin_usdt < 0 or open_positions < 0:
        return reject("Некорректное состояние открытого портфеля")
    if not (0 <= fee_rate_per_side < 0.01 and 0 <= slippage_round_trip < 0.05):
        return reject("Некорректные параметры комиссий или проскальзывания")

    distance = (entry_price - stop_price) / entry_price
    if distance < MIN_STOP_PCT or distance > MAX_STOP_PCT:
        return reject("Стоп вне допустимого диапазона 2–10%", distance)
    if open_positions >= MAX_POSITIONS:
        return reject("Достигнут лимит 20 открытых позиций", distance)

    portfolio_risk_cap = deposit_usdt * PORTFOLIO_RISK_CAP_PCT
    trade_risk_cap = deposit_usdt * RISK_PER_TRADE_PCT
    remaining_portfolio_risk = portfolio_risk_cap - open_risk_usdt
    risk_budget = min(trade_risk_cap, remaining_portfolio_risk)
    if risk_budget <= 0:
        return reject("Исчерпан общий лимит риска портфеля 5%", distance)

    portfolio_margin_cap = deposit_usdt * PORTFOLIO_MARGIN_CAP_PCT
    margin_available = min(MARGIN_PER_POSITION_CAP, portfolio_margin_cap - open_margin_usdt)
    if margin_available <= 0:
        return reject("Недостаточно свободной маржи: резерв 20% должен сохраняться", distance)

    if maintenance_margin_rate is None:
        return reject("Нет актуального maintenance margin rate Bybit для этой пары", distance)
    if not (0 <= maintenance_margin_rate < 0.25):
        return reject("Некорректный maintenance margin rate", distance)

    # Select the highest leverage whose estimated liquidation price remains
    # below the stop by at least 0.5 ATR. This is only a pre-filter.
    liquidation_buffer = 0.5 * atr
    leverage = 0
    liquidation_price = None
    for candidate in range(MAX_LEVERAGE, 0, -1):
        estimate = entry_price * (1.0 - 1.0 / candidate + maintenance_margin_rate)
        if estimate < stop_price - liquidation_buffer:
            leverage = candidate
            liquidation_price = max(0.0, estimate)
            break
    if leverage == 0:
        return reject("Нельзя подтвердить безопасное расстояние до ликвидации", distance)

    loss_cost_ratio = distance + (2.0 * fee_rate_per_side) + slippage_round_trip
    notional_by_risk = risk_budget / loss_cost_ratio
    notional_by_margin = margin_available * leverage
    notional = min(notional_by_risk, notional_by_margin)
    if notional <= 0 or not isfinite(notional):
        return reject("Размер позиции после ограничений равен нулю", distance)

    margin = notional / leverage
    price_loss = notional * distance
    fees = notional * 2.0 * fee_rate_per_side
    slippage = notional * slippage_round_trip
    estimated_loss = price_loss + fees + slippage
    take_profit = entry_price + 3.0 * (entry_price - stop_price)

    return RiskPlan(
        True,
        "PAPER-план рассчитан; перед открытием требуется проверка актуального risk tier и funding",
        entry_price,
        stop_price,
        take_profit,
        distance,
        leverage,
        notional,
        margin,
        estimated_loss,
        fees,
        slippage,
        open_risk_usdt + estimated_loss,
        open_margin_usdt + margin,
        liquidation_price,
        "ESTIMATE_ONLY",
    )


class RiskCheckRequest(BaseModel):
    entry_price: float = Field(gt=0)
    stop_price: float = Field(gt=0)
    atr: float = Field(gt=0)
    deposit_usdt: float = Field(default=DEFAULT_DEPOSIT, gt=0)
    open_risk_usdt: float = Field(default=0, ge=0)
    open_margin_usdt: float = Field(default=0, ge=0)
    open_positions: int = Field(default=0, ge=0, le=MAX_POSITIONS)
    maintenance_margin_rate: Optional[float] = Field(default=None, ge=0, lt=0.25)


@router.post("/api/v1/futures/paper/risk-check")
async def futures_paper_risk_check(request: RiskCheckRequest):
    plan = build_risk_plan(**request.model_dump())
    return {
        "mode": "PAPER",
        "market": "Bybit USDT Perpetual",
        "real_orders_enabled": False,
        "risk_policy": {
            "per_trade_max_usdt": request.deposit_usdt * RISK_PER_TRADE_PCT,
            "portfolio_max_usdt": request.deposit_usdt * PORTFOLIO_RISK_CAP_PCT,
            "portfolio_margin_max_usdt": request.deposit_usdt * PORTFOLIO_MARGIN_CAP_PCT,
            "reserve_pct": 20,
            "max_positions": MAX_POSITIONS,
        },
        "plan": plan.to_dict(),
    }
