"""Pure position accounting and exit rules for Futures PAPER.

No exchange orders are sent from this module. A worker can call these helpers
after polling Bybit public prices and persist the result in the isolated ledger.
"""
from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from typing import Optional

FEE_RATE_PER_SIDE = 0.00055
COOLDOWN_HOURS = 12


@dataclass(frozen=True)
class ExitDecision:
    should_close: bool
    close_reason: Optional[str]
    close_price: Optional[float]


def evaluate_long_exit(
    *,
    mark_price: float,
    stop_loss: float,
    take_profit: float,
) -> ExitDecision:
    """Check LONG stop/target. If a price gap crosses both, stop wins conservatively."""
    if min(mark_price, stop_loss, take_profit) <= 0:
        raise ValueError("Prices must be positive")
    if stop_loss >= take_profit:
        raise ValueError("LONG stop must be below take profit")
    if mark_price <= stop_loss:
        return ExitDecision(True, "STOP_LOSS", mark_price)
    if mark_price >= take_profit:
        return ExitDecision(True, "TAKE_PROFIT", mark_price)
    return ExitDecision(False, None, None)


def calculate_long_realized_pnl(
    *,
    entry_price: float,
    exit_price: float,
    quantity: float,
    funding_paid_usdt: float = 0.0,
    fee_rate_per_side: float = FEE_RATE_PER_SIDE,
) -> dict[str, float]:
    """Calculate realized LONG PnL including entry/exit fees and funding paid."""
    if min(entry_price, exit_price, quantity) <= 0:
        raise ValueError("Entry, exit and quantity must be positive")
    if funding_paid_usdt < 0 or not 0 <= fee_rate_per_side < 0.01:
        raise ValueError("Invalid funding or fee rate")
    entry_value = entry_price * quantity
    exit_value = exit_price * quantity
    entry_fee = entry_value * fee_rate_per_side
    exit_fee = exit_value * fee_rate_per_side
    gross = exit_value - entry_value
    net = gross - entry_fee - exit_fee - funding_paid_usdt
    return {
        "gross_pnl_usdt": round(gross, 8),
        "entry_fee_usdt": round(entry_fee, 8),
        "exit_fee_usdt": round(exit_fee, 8),
        "funding_paid_usdt": round(funding_paid_usdt, 8),
        "net_pnl_usdt": round(net, 8),
    }


def cooldown_until(closed_at: datetime) -> datetime:
    """Block same symbol for 12 hours after a closed PAPER position."""
    if closed_at.tzinfo is None:
        raise ValueError("closed_at must be timezone-aware")
    return closed_at.astimezone(timezone.utc) + timedelta(hours=COOLDOWN_HOURS)


def is_symbol_blocked(blocked_until: Optional[datetime], now: datetime) -> bool:
    if blocked_until is None:
        return False
    if blocked_until.tzinfo is None or now.tzinfo is None:
        raise ValueError("Cooldown timestamps must be timezone-aware")
    return blocked_until > now


def portfolio_risk_allowed(open_risk_usdt: float, next_trade_risk_usdt: float) -> bool:
    """Strict 500 USDT aggregate risk ceiling on the 10,000 USDT PAPER account."""
    if open_risk_usdt < 0 or next_trade_risk_usdt < 0:
        return False
    return open_risk_usdt + next_trade_risk_usdt <= 500.0 + 1e-8
