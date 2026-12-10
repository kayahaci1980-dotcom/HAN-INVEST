"""Risk-only primitives for the isolated Bybit USDT perpetual PAPER engine.

This module never submits exchange orders. Live Bybit risk tiers are used for
risk-check/bybit; the legacy manual-rate path remains estimate-only.
"""
from __future__ import annotations

import time
from dataclasses import asdict, dataclass
from math import isfinite
from typing import Optional

import httpx
from fastapi import APIRouter, HTTPException
from pydantic import BaseModel, Field

router = APIRouter()
BYBIT_BASE = "https://api.bybit.com"
FEE_RATE_PER_SIDE = 0.00055
DEFAULT_DEPOSIT = 10_000.0
RISK_PER_TRADE_PCT = 0.01
PORTFOLIO_RISK_CAP_PCT = 0.10
# Maximum isolated margin allocated to one virtual position (not max loss).
MARGIN_PER_POSITION_CAP = 1_000.0
PORTFOLIO_MARGIN_CAP_PCT = 0.95
MAX_POSITIONS = 10
MAX_LEVERAGE = 5
MIN_STOP_PCT = 0.02
MAX_STOP_PCT = 0.10
SLIPPAGE_ROUND_TRIP_RESERVE = 0.0
_RISK_TIER_CACHE: dict[str, tuple[float, list[dict]]] = {}
RISK_TIER_CACHE_SECONDS = 900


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
    risk_tier_id: Optional[int]
    risk_limit_value_usdt: Optional[float]
    maintenance_margin_rate: Optional[float]
    maintenance_margin_deduction_usdt: Optional[float]

    def to_dict(self) -> dict:
        return asdict(self)


def _finite_positive(value: float) -> bool:
    return isfinite(value) and value > 0.0


def calculate_isolated_long_liquidation_price(
    *,
    entry_price: float,
    quantity: float,
    leverage: int,
    maintenance_margin_rate: float,
    mm_deduction: float,
    fee_rate_per_side: float = FEE_RATE_PER_SIDE,
    extra_margin_usdt: float = 0.0,
) -> float:
    """Bybit USDT isolated LONG liquidation formula using the selected risk tier.

    Formula:
    [EP*Q - EP*Q/L - ExtraMargin/(1-fee) - MMDeduction]
    / [Q - Q*MMR]
    """
    values = (entry_price, quantity, maintenance_margin_rate)
    if not all(_finite_positive(v) for v in values):
        raise ValueError("Entry, quantity and MMR must be positive")
    if leverage < 1 or mm_deduction < 0 or extra_margin_usdt < 0:
        raise ValueError("Invalid leverage, MM deduction or extra margin")
    if not 0 <= fee_rate_per_side < 0.01 or maintenance_margin_rate >= 1:
        raise ValueError("Invalid fee rate or MMR")
    denominator = quantity * (1.0 - maintenance_margin_rate)
    if denominator <= 0:
        raise ValueError("Invalid liquidation denominator")
    numerator = (
        entry_price * quantity
        - (entry_price * quantity / leverage)
        - (extra_margin_usdt / (1.0 - fee_rate_per_side))
        - mm_deduction
    )
    result = numerator / denominator
    if not isfinite(result) or result <= 0:
        raise ValueError("Calculated liquidation price is not positive")
    return result


async def fetch_bybit_risk_tiers(symbol: str) -> list[dict]:
    """Fetch current risk tiers for one Bybit USDT linear perpetual symbol."""
    clean = symbol.strip().upper()
    if not clean.endswith("USDT") or not clean[:-4].isalnum():
        raise ValueError("Symbol must be a USDT perpetual, for example BTCUSDT")
    cached = _RISK_TIER_CACHE.get(clean)
    now = time.monotonic()
    if cached and now - cached[0] < RISK_TIER_CACHE_SECONDS:
        return cached[1]
    async with httpx.AsyncClient(timeout=12.0) as client:
        response = await client.get(
            f"{BYBIT_BASE}/v5/market/risk-limit",
            params={"category": "linear", "symbol": clean},
            headers={"User-Agent": "HAN-INVEST-Futures-PAPER/1.0"},
        )
        response.raise_for_status()
        payload = response.json()
    if not isinstance(payload, dict) or payload.get("retCode") != 0:
        raise ValueError("Bybit risk-tier response is invalid")
    rows = (payload.get("result") or {}).get("list") or []
    tiers = []
    for row in rows:
        try:
            tier = {
                "id": int(row["id"]),
                "risk_limit_value": float(row["riskLimitValue"]),
                "maintenance_margin_rate": float(row["maintenanceMargin"]),
                "initial_margin_rate": float(row["initialMargin"]),
                "max_leverage": float(row["maxLeverage"]),
                "mm_deduction": float(row.get("mmDeduction") or 0),
            }
        except (KeyError, TypeError, ValueError):
            continue
        if (
            tier["risk_limit_value"] > 0
            and 0 <= tier["maintenance_margin_rate"] < 0.25
            and tier["max_leverage"] >= 1
            and tier["mm_deduction"] >= 0
        ):
            tiers.append(tier)
    tiers.sort(key=lambda item: item["risk_limit_value"])
    if not tiers:
        raise ValueError("Bybit returned no valid risk tiers for this symbol")
    _RISK_TIER_CACHE[clean] = (now, tiers)
    return tiers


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
    risk_tiers: Optional[list[dict]] = None,
) -> RiskPlan:
    """Size a LONG paper position under per-trade and portfolio risk limits.

    When risk_tiers is provided, position size is matched to the applicable
    Bybit tier and its maximum leverage, MMR and MM deduction. Without live
    tiers the result is estimate-only and must not be used for entry.
    """
    def reject(reason: str, distance: float = 0.0) -> RiskPlan:
        return RiskPlan(False, reason, entry_price, stop_price, 0.0, distance,
                        0, 0.0, 0.0, 0.0, 0.0, 0.0,
                        open_risk_usdt, open_margin_usdt, None, "NOT_CHECKED",
                        None, None, maintenance_margin_rate, None)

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
        return reject("Достигнут лимит 10 открытых позиций", distance)

    portfolio_risk_cap = deposit_usdt * PORTFOLIO_RISK_CAP_PCT
    trade_risk_cap = deposit_usdt * RISK_PER_TRADE_PCT
    risk_budget = min(trade_risk_cap, portfolio_risk_cap - open_risk_usdt)
    if risk_budget <= 0:
        return reject("Исчерпан общий лимит риска портфеля 10%", distance)

    portfolio_margin_cap = deposit_usdt * PORTFOLIO_MARGIN_CAP_PCT
    margin_available = min(MARGIN_PER_POSITION_CAP, portfolio_margin_cap - open_margin_usdt)
    if margin_available <= 0:
        return reject("Недостаточно свободной маржи: резерв 5% должен сохраняться", distance)

    loss_cost_ratio = distance + (2.0 * fee_rate_per_side) + slippage_round_trip
    notional_by_risk = risk_budget / loss_cost_ratio
    liquidation_buffer = 0.5 * atr
    selected_tier = None
    leverage = 0
    notional = 0.0
    liquidation_price = None
    mmr = maintenance_margin_rate
    mm_deduction = 0.0
    tier_id = None
    tier_limit = None
    liquidation_check = "ESTIMATE_ONLY"

    if risk_tiers:
        # Evaluate each tier using that tier's own leverage ceiling. A tier is
        # valid only when the resulting notional lies above the previous
        # tier's limit and at or below this tier's limit.
        ordered_tiers = sorted(risk_tiers, key=lambda x: float(x["risk_limit_value"]))
        lower_limit = 0.0
        for tier in ordered_tiers:
            upper_limit = float(tier["risk_limit_value"])
            allowed = min(MAX_LEVERAGE, int(float(tier["max_leverage"])))
            if allowed < 1 or upper_limit <= lower_limit:
                lower_limit = upper_limit
                continue
            candidate_notional = min(notional_by_risk, margin_available * allowed)
            if lower_limit < candidate_notional <= upper_limit:
                selected_tier = tier
                leverage = allowed
                notional = candidate_notional
                mmr = float(tier["maintenance_margin_rate"])
                mm_deduction = float(tier["mm_deduction"])
                tier_id = int(tier["id"])
                tier_limit = upper_limit
                break
            lower_limit = upper_limit
        if selected_tier is None:
            return reject("Размер позиции не соответствует доступным risk tiers Bybit", distance)
        quantity = notional / entry_price
        try:
            liquidation_price = calculate_isolated_long_liquidation_price(
                entry_price=entry_price,
                quantity=quantity,
                leverage=leverage,
                maintenance_margin_rate=mmr,
                mm_deduction=mm_deduction,
                fee_rate_per_side=fee_rate_per_side,
            )
        except ValueError as exc:
            return reject(str(exc), distance)
        liquidation_check = "BYBIT_RISK_TIER_FORMULA"
    else:
        if maintenance_margin_rate is None:
            return reject("Нет актуального maintenance margin rate Bybit для этой пары", distance)
        if not (0 <= maintenance_margin_rate < 0.25):
            return reject("Некорректный maintenance margin rate", distance)
        for candidate in range(MAX_LEVERAGE, 0, -1):
            candidate_notional = min(notional_by_risk, margin_available * candidate)
            candidate_qty = candidate_notional / entry_price
            try:
                estimate = calculate_isolated_long_liquidation_price(
                    entry_price=entry_price,
                    quantity=candidate_qty,
                    leverage=candidate,
                    maintenance_margin_rate=maintenance_margin_rate,
                    mm_deduction=0.0,
                    fee_rate_per_side=fee_rate_per_side,
                )
            except ValueError:
                continue
            if estimate < stop_price - liquidation_buffer:
                leverage, notional, liquidation_price = candidate, candidate_notional, estimate
                break
        if leverage == 0:
            return reject("Нельзя подтвердить безопасное расстояние до ликвидации", distance)

    if liquidation_price is None or liquidation_price >= stop_price - liquidation_buffer:
        return reject("Ликвидация слишком близко к стопу по расчёту Bybit", distance)

    margin = notional / leverage
    price_loss = notional * distance
    fees = notional * 2.0 * fee_rate_per_side
    slippage = notional * slippage_round_trip
    estimated_loss = price_loss + fees + slippage
    take_profit = entry_price + 3.0 * (entry_price - stop_price)

    return RiskPlan(
        True,
        "PAPER-план рассчитан по актуальному risk tier Bybit",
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
        liquidation_check,
        tier_id,
        tier_limit,
        mmr,
        mm_deduction if risk_tiers else None,
    )



def calculate_long_stop_from_hourly_candles(
    candles_newest_first: list[list[str]],
    entry_price: float,
) -> tuple[float, float]:
    """Return (stop, ATR14) from closed hourly Bybit candles.

    Stop is 0.25 ATR below the lowest low of the last five closed hours.
    The current, still-forming hourly candle is excluded.
    """
    if not _finite_positive(entry_price):
        raise ValueError("Entry price must be positive")
    rows = list(reversed(candles_newest_first))
    if rows:
        rows = rows[:-1]
    if len(rows) < 15:
        raise ValueError("At least 15 closed hourly candles are required")
    try:
        highs = [float(row[2]) for row in rows]
        lows = [float(row[3]) for row in rows]
        closes = [float(row[4]) for row in rows]
    except (TypeError, ValueError, IndexError) as exc:
        raise ValueError("Invalid Bybit hourly candle format") from exc
    if any(not _finite_positive(x) for x in highs + lows + closes):
        raise ValueError("Hourly candles contain invalid prices")
    if any(low > high for low, high in zip(lows, highs)):
        raise ValueError("Hourly candle low exceeds high")

    true_ranges = []
    for index in range(1, len(rows)):
        true_ranges.append(max(
            highs[index] - lows[index],
            abs(highs[index] - closes[index - 1]),
            abs(lows[index] - closes[index - 1]),
        ))
    atr14 = sum(true_ranges[-14:]) / 14.0
    lowest_low_5h = min(lows[-5:])
    # Keep the structure-based stop, but fit it to the engine's explicit
    # 2–10% risk policy. A stop closer than 2% is widened to 2%; a stop
    # farther than 10% is capped at 10%. Position sizing then uses this
    # final stop, so the monetary risk remains controlled by build_risk_plan.
    raw_stop = lowest_low_5h - 0.25 * atr14
    if raw_stop <= 0:
        raise ValueError("Calculated structure stop is not positive")
    raw_distance = (entry_price - raw_stop) / entry_price
    if raw_distance > MAX_STOP_PCT:
        raise ValueError("Структурный стоп дальше 10%: сделка пропускается")
    distance = max(MIN_STOP_PCT, raw_distance)
    stop_price = entry_price * (1.0 - distance)
    if stop_price <= 0 or not MIN_STOP_PCT <= (entry_price - stop_price) / entry_price <= MAX_STOP_PCT:
        raise ValueError("Unable to fit calculated stop to the allowed 2–10% range")
    return stop_price, atr14


class RiskCheckRequest(BaseModel):
    entry_price: float = Field(gt=0)
    stop_price: float = Field(gt=0)
    atr: float = Field(gt=0)
    deposit_usdt: float = Field(default=DEFAULT_DEPOSIT, gt=0)
    open_risk_usdt: float = Field(default=0, ge=0)
    open_margin_usdt: float = Field(default=0, ge=0)
    open_positions: int = Field(default=0, ge=0, le=MAX_POSITIONS)
    maintenance_margin_rate: Optional[float] = Field(default=None, ge=0, lt=0.25)


class BybitRiskCheckRequest(RiskCheckRequest):
    symbol: str = Field(min_length=5, max_length=30, pattern=r"^[A-Za-z0-9]+USDT$")


@router.get("/api/v1/futures/paper/risk-tiers/{symbol}")
async def futures_paper_risk_tiers(symbol: str):
    try:
        tiers = await fetch_bybit_risk_tiers(symbol)
    except (httpx.HTTPError, ValueError, KeyError, TypeError) as exc:
        raise HTTPException(status_code=503, detail="Не удалось получить risk tiers Bybit.") from exc
    return {
        "mode": "PAPER",
        "symbol": symbol.upper(),
        "source": "Bybit public /v5/market/risk-limit",
        "tiers": tiers,
        "real_orders_enabled": False,
    }


@router.post("/api/v1/futures/paper/risk-check/bybit")
async def futures_paper_risk_check_bybit(request: BybitRiskCheckRequest):
    try:
        tiers = await fetch_bybit_risk_tiers(request.symbol)
    except (httpx.HTTPError, ValueError, KeyError, TypeError) as exc:
        raise HTTPException(status_code=503, detail="Не удалось получить актуальные risk tiers Bybit.") from exc
    values = request.model_dump(exclude={"symbol", "maintenance_margin_rate"})
    plan = build_risk_plan(**values, risk_tiers=tiers)
    return {
        "mode": "PAPER",
        "market": "Bybit USDT Perpetual",
        "symbol": request.symbol.upper(),
        "risk_source": "LIVE_BYBIT_RISK_TIERS",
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


class ManualOpenRequest(BaseModel):
    symbol: str = Field(min_length=5, max_length=30, pattern=r"^[A-Z0-9]+USDT$")


@router.post("/api/v1/futures/paper/manual-open")
async def futures_paper_manual_open(request: ManualOpenRequest):
    """Open one virtual LONG using the same live market, risk and ledger checks as auto-entry."""
    import os
    import asyncpg

    symbol = request.symbol.strip().upper()
    database_url = os.getenv("DATABASE_URL", "").strip()
    if not database_url:
        raise HTTPException(status_code=503, detail="Futures PAPER database is not configured.")
    if database_url.startswith("postgres://"):
        database_url = "postgresql://" + database_url[len("postgres://"):]
    ssl = "require" if ".supabase.co" in database_url else None
    connection = None
    try:
        connection = await asyncpg.connect(database_url, ssl=ssl, timeout=10)
        account = await connection.fetchrow(
            "select enabled from public.futures_paper_account where id = 1"
        )
        if account is None:
            raise HTTPException(status_code=503, detail="Futures PAPER account is not initialized.")
        if not account["enabled"]:
            raise HTTPException(status_code=409, detail="PAPER-счёт выключен. Включите AUTO перед виртуальной покупкой.")
        from app.futures_paper_worker import open_candidates_once
        async with httpx.AsyncClient(
            timeout=25.0, headers={"User-Agent": "HAN-INVEST-Futures-PAPER/1.0"}
        ) as client:
            result = await open_candidates_once(
                connection, client, {"candidates": [{"symbol": symbol}]}
            )
        if result.get("opened", 0) < 1:
            reason = (result.get("skipped") or {}).get(symbol)
            if not reason:
                reason = "Символ не попал в список кандидатов Futures LONG или сканер не вернул его."
            raise HTTPException(
                status_code=409,
                detail={"message": "Позиция PAPER не открыта", "symbol": symbol, "reason": reason},
            )
        return {
            "ok": True, "mode": "FUTURES_PAPER", "exchange": "BYBIT USDT PERPETUAL",
            "symbol": symbol, "opened": result["opened"],
            "real_orders_enabled": False,
        }
    except HTTPException:
        raise
    except (ValueError, httpx.HTTPError, asyncpg.PostgresError) as exc:
        raise HTTPException(status_code=503, detail="Не удалось открыть виртуальную Futures PAPER-позицию.") from exc
    finally:
        if connection is not None:
            await connection.close()


@router.get("/api/v1/futures/paper/state")
async def futures_paper_state():
    """Read-only snapshot for the Android Futures PAPER dashboard."""
    import os
    import asyncpg

    database_url = os.getenv("DATABASE_URL", "").strip()
    if not database_url:
        raise HTTPException(status_code=503, detail="Futures PAPER database is not configured.")
    if database_url.startswith("postgres://"):
        database_url = "postgresql://" + database_url[len("postgres://"):]
    ssl = "require" if ".supabase.co" in database_url else None
    connection = None
    try:
        connection = await asyncpg.connect(database_url, ssl=ssl, timeout=10)
        account = await connection.fetchrow(
            """select initial_balance_usdt, cash_balance_usdt,
                      realized_pnl_usdt, fees_paid_usdt, enabled, updated_at
                 from public.futures_paper_account where id = 1"""
        )
        if account is None:
            raise HTTPException(status_code=503, detail="Futures PAPER account is not initialized.")
        # Refresh marks in the state request as a second path in addition to
        # the background worker. This prevents the dashboard from displaying
        # entry prices indefinitely if the worker is delayed or unavailable.
        price_refresh = {"status": "not_needed", "updated": 0}
        positions = await connection.fetch(
            """select id, symbol, quantity, entry_price, mark_price, stop_loss,
                      take_profit, leverage, notional_usdt, margin_usdt,
                      planned_risk_usdt, unrealized_pnl_usdt, funding_paid_usdt,
                      opened_at
                 from public.futures_paper_positions
                where status = 'OPEN' order by opened_at desc limit 100"""
        )
        if positions:
            try:
                async with httpx.AsyncClient(timeout=8.0) as client:
                    response = await client.get(
                        f"{BYBIT_BASE}/v5/market/tickers",
                        params={"category": "linear"},
                    )
                    response.raise_for_status()
                    payload = response.json()
                if not isinstance(payload, dict) or payload.get("retCode") != 0:
                    raise ValueError("Bybit returned an invalid ticker response")
                prices = {}
                for item in (payload.get("result") or {}).get("list") or []:
                    try:
                        symbol = str(item.get("symbol") or "").upper()
                        mark = float(item.get("markPrice") or 0)
                        if symbol and isfinite(mark) and mark > 0:
                            prices[symbol] = mark
                    except (TypeError, ValueError):
                        continue
                refreshed = 0
                for position in positions:
                    mark = prices.get(str(position["symbol"]).upper())
                    if mark is None:
                        continue
                    await connection.fetchval(
                        "select public.futures_paper_mark_position($1, $2)",
                        position["id"], mark,
                    )
                    refreshed += 1
                price_refresh = {"status": "ok", "updated": refreshed}
                # Read the database again so both position rows and account
                # totals below use the same freshly marked snapshot.
                positions = await connection.fetch(
                    """select id, symbol, quantity, entry_price, mark_price, stop_loss,
                              take_profit, leverage, notional_usdt, margin_usdt,
                              planned_risk_usdt, unrealized_pnl_usdt, funding_paid_usdt,
                              opened_at
                         from public.futures_paper_positions
                        where status = 'OPEN' order by opened_at desc limit 100"""
                )
            except (httpx.HTTPError, ValueError, TypeError, KeyError) as exc:
                price_refresh = {"status": "bybit_unavailable", "updated": 0}

        trades = await connection.fetch(
            """select event_type, symbol, direction, price, quantity, value_usdt,
                      fee_usdt, funding_usdt, pnl_usdt, reason, created_at
                 from public.futures_paper_trades
                order by created_at desc limit 30"""
        )
        open_margin = sum(float(p["margin_usdt"]) for p in positions)
        open_risk = sum(float(p["planned_risk_usdt"]) for p in positions)
        initial = float(account["initial_balance_usdt"])
        cash = float(account["cash_balance_usdt"])
        realized = float(account["realized_pnl_usdt"])
        unrealized = sum(float(p["unrealized_pnl_usdt"]) for p in positions)
        return {
            "mode": "FUTURES_PAPER",
            "exchange": "Bybit USDT Perpetual",
            "direction": "LONG",
            "enabled": bool(account["enabled"]),
            "real_orders_enabled": False,
            "worker_configured": os.getenv("FUTURES_PAPER_WORKER_ENABLED", "false").strip().lower() in {"1", "true", "yes"},
            "price_refresh": price_refresh,
            "account": {
                "initial_balance_usdt": initial,
                "cash_balance_usdt": cash,
                "realized_pnl_usdt": realized,
                "unrealized_pnl_usdt": unrealized,
                "equity_usdt": initial + realized + unrealized,
                "fees_paid_usdt": float(account["fees_paid_usdt"]),
                "open_margin_usdt": open_margin,
                "open_risk_usdt": open_risk,
                "updated_at": account["updated_at"].isoformat() if account["updated_at"] else None,
            },
            "risk_policy": {
                "max_margin_per_position_usdt": 1000,
                "max_loss_per_position_usdt": 100,
                "max_portfolio_risk_usdt": 1000,
                "max_portfolio_margin_usdt": 9500,
                "max_positions": 10,
                "max_leverage": 5,
                "risk_per_trade_pct": 1,
                "fee_rate_per_side": 0.00055,
                "scan_interval_seconds": 900,
                "price_check_interval_seconds": 30,
            },
            "open_positions": [
                {
                    "id": str(p["id"]), "symbol": p["symbol"],
                    "quantity": float(p["quantity"]),
                    "entry_price": float(p["entry_price"]),
                    "mark_price": float(p["mark_price"]),
                    "stop_loss": float(p["stop_loss"]),
                    "take_profit": float(p["take_profit"]),
                    "leverage": int(p["leverage"]),
                    "notional_usdt": float(p["notional_usdt"]),
                    "margin_usdt": float(p["margin_usdt"]),
                    "planned_risk_usdt": float(p["planned_risk_usdt"]),
                    "unrealized_pnl_usdt": float(p["unrealized_pnl_usdt"]),
                    "funding_paid_usdt": float(p["funding_paid_usdt"]),
                    "opened_at": p["opened_at"].isoformat(),
                } for p in positions
            ],
            "recent_trades": [
                {
                    "event_type": t["event_type"], "symbol": t["symbol"],
                    "direction": t["direction"], "price": float(t["price"]),
                    "quantity": float(t["quantity"]), "value_usdt": float(t["value_usdt"]),
                    "fee_usdt": float(t["fee_usdt"]), "funding_usdt": float(t["funding_usdt"]),
                    "pnl_usdt": float(t["pnl_usdt"]) if t["pnl_usdt"] is not None else None,
                    "reason": t["reason"], "created_at": t["created_at"].isoformat(),
                } for t in trades
            ],
        }
    except HTTPException:
        raise
    except Exception as exc:
        raise HTTPException(status_code=503, detail="Futures PAPER state is temporarily unavailable.") from exc
    finally:
        if connection is not None:
            await connection.close()


class ClosePositionRequest(BaseModel):
    position_id: str = Field(min_length=36, max_length=36, pattern=r"^[0-9a-fA-F-]{36}$")


@router.post("/api/v1/futures/paper/close")
async def futures_paper_manual_close(request: ClosePositionRequest):
    """Close one virtual PAPER position at the current public Bybit mark price."""
    import os
    import asyncpg
    from uuid import UUID

    database_url = os.getenv("DATABASE_URL", "").strip()
    if not database_url:
        raise HTTPException(status_code=503, detail="Futures PAPER database is not configured.")
    if database_url.startswith("postgres://"):
        database_url = "postgresql://" + database_url[len("postgres://"):]
    ssl = "require" if ".supabase.co" in database_url else None
    connection = None
    try:
        position_id = UUID(request.position_id)
        connection = await asyncpg.connect(database_url, ssl=ssl, timeout=10)
        position = await connection.fetchrow(
            """select id, symbol, quantity, funding_paid_usdt
                 from public.futures_paper_positions
                where id = $1 and status = 'OPEN'""",
            position_id,
        )
        if position is None:
            raise HTTPException(status_code=404, detail="Открытая PAPER-позиция не найдена.")
        async with httpx.AsyncClient(timeout=12.0) as client:
            response = await client.get(
                f"{BYBIT_BASE}/v5/market/tickers",
                params={"category": "linear", "symbol": position["symbol"]},
                headers={"User-Agent": "HAN-INVEST-Futures-PAPER/1.0"},
            )
            response.raise_for_status()
            payload = response.json()
        if not isinstance(payload, dict) or payload.get("retCode") != 0:
            raise ValueError("Bybit ticker response is invalid")
        rows = (payload.get("result") or {}).get("list") or []
        if not rows:
            raise ValueError("Bybit mark price is unavailable")
        close_price = float(rows[0].get("markPrice") or 0)
        if close_price <= 0:
            raise ValueError("Bybit mark price is invalid")
        pnl = await connection.fetchval(
            """select public.futures_paper_close_position($1, $2, $3)""",
            position_id, close_price, "MANUAL_SELL",
        )
        return {
            "ok": True, "mode": "PAPER", "symbol": position["symbol"],
            "close_price": close_price, "realized_pnl_usdt": float(pnl),
            "real_orders_enabled": False,
        }
    except HTTPException:
        raise
    except (ValueError, httpx.HTTPError, asyncpg.PostgresError) as exc:
        raise HTTPException(status_code=503, detail="Не удалось закрыть PAPER-позицию. Попробуйте обновить цену и повторить.") from exc
    finally:
        if connection is not None:
            await connection.close()


@router.post("/api/v1/futures/paper/enable")
async def futures_paper_enable():
    """Enable new virtual PAPER entries; this never enables real exchange orders."""
    import os
    import asyncpg

    database_url = os.getenv("DATABASE_URL", "").strip()
    if not database_url:
        raise HTTPException(status_code=503, detail="Futures PAPER database is not configured.")
    if database_url.startswith("postgres://"):
        database_url = "postgresql://" + database_url[len("postgres://"):]
    ssl = "require" if ".supabase.co" in database_url else None
    connection = None
    try:
        connection = await asyncpg.connect(database_url, ssl=ssl, timeout=10)
        row = await connection.fetchrow(
            """update public.futures_paper_account
                  set enabled = true, updated_at = now()
                where id = 1
             returning enabled"""
        )
        if row is None:
            raise HTTPException(status_code=503, detail="Futures PAPER account is not initialized.")
        return {"ok": True, "enabled": True, "mode": "FUTURES_PAPER", "real_orders_enabled": False}
    except HTTPException:
        raise
    except asyncpg.PostgresError as exc:
        raise HTTPException(status_code=503, detail="Не удалось включить Futures PAPER.") from exc
    finally:
        if connection is not None:
            await connection.close()


@router.post("/api/v1/futures/paper/emergency-stop")
async def futures_paper_emergency_stop():
    """Disable new automatic entries; existing PAPER positions remain monitored."""
    import os
    import asyncpg

    database_url = os.getenv("DATABASE_URL", "").strip()
    if not database_url:
        raise HTTPException(status_code=503, detail="Futures PAPER database is not configured.")
    if database_url.startswith("postgres://"):
        database_url = "postgresql://" + database_url[len("postgres://"):]
    ssl = "require" if ".supabase.co" in database_url else None
    connection = None
    try:
        connection = await asyncpg.connect(database_url, ssl=ssl, timeout=10)
        row = await connection.fetchrow(
            """update public.futures_paper_account
                  set enabled = false, updated_at = now()
                where id = 1
             returning enabled"""
        )
        if row is None:
            raise HTTPException(status_code=503, detail="Futures PAPER account is not initialized.")
        return {
            "ok": True, "enabled": False,
            "message": "Новые PAPER-входы остановлены. Открытые позиции продолжают контролироваться.",
            "real_orders_enabled": False,
        }
    except HTTPException:
        raise
    except asyncpg.PostgresError as exc:
        raise HTTPException(status_code=503, detail="Не удалось выполнить экстренную остановку.") from exc
    finally:
        if connection is not None:
            await connection.close()
