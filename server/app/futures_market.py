"""Bybit USDT perpetual hot-volume scanner for PAPER research only.

Uses public market endpoints; never places orders or requests API credentials.
"""
from __future__ import annotations

import asyncio
import time
from datetime import datetime, timezone
from statistics import median
from typing import Any

import httpx
from fastapi import APIRouter, HTTPException, Query

router = APIRouter()
BASE = "https://api.bybit.com"
SCAN_TTL_SECONDS = 900
MAX_SCAN_PAIRS = 500
MIN_TURNOVER_24H = 100_000.0
MAX_TURNOVER_24H = 10_000_000.0
MIN_GROWTH_TURNOVER = 200_000.0
HOT_MULTIPLE = 2.0
FIVE_HOUR_AVG_MULTIPLE = 5.0
_cache: tuple[float, dict[str, Any]] | None = None


def calculate_hourly_indicators(candles_newest_first: list[list[str]]) -> dict[str, float | None]:
    """Calculate indicators from closed hourly Bybit candles."""
    rows = list(reversed(candles_newest_first))
    if rows:
        rows = rows[:-1]
    try:
        highs = [float(row[2]) for row in rows]
        lows = [float(row[3]) for row in rows]
        closes = [float(row[4]) for row in rows]
        if len(closes) < 51 or any(x <= 0 for x in closes):
            return {"rsi_14": None, "atr_14": None, "ema20": None, "ma20": None, "ma50": None}
        changes = [closes[i] - closes[i - 1] for i in range(1, len(closes))]
        gains = [max(x, 0.0) for x in changes[-14:]]
        losses = [max(-x, 0.0) for x in changes[-14:]]
        avg_gain = sum(gains) / 14
        avg_loss = sum(losses) / 14
        rsi = 100.0 if avg_loss == 0 and avg_gain > 0 else (50.0 if avg_loss == 0 else 100.0 - 100.0 / (1.0 + avg_gain / avg_loss))
        true_ranges = []
        for i in range(1, len(rows)):
            true_ranges.append(max(highs[i] - lows[i], abs(highs[i] - closes[i-1]), abs(lows[i] - closes[i-1])))
        atr = sum(true_ranges[-14:]) / 14
        alpha = 2.0 / 21.0
        ema = closes[-20]
        for value in closes[-19:]:
            ema = alpha * value + (1.0 - alpha) * ema
        return {
            "rsi_14": round(rsi, 2), "atr_14": round(atr, 8),
            "ema20": round(ema, 8), "ma20": round(sum(closes[-20:]) / 20, 8),
            "ma50": round(sum(closes[-50:]) / 50, 8),
        }
    except (ValueError, TypeError, IndexError, ZeroDivisionError):
        return {"rsi_14": None, "atr_14": None, "ema20": None, "ma20": None, "ma50": None}


def evaluate_hot_volume(
    candles_newest_first: list[list[str]],
    turnover_24h: float,
    *,
    now_ms: int | None = None,
) -> dict[str, Any]:
    """Evaluate closed hourly Bybit linear candles; candle rows use V5 format."""
    if not MIN_TURNOVER_24H <= turnover_24h <= MAX_TURNOVER_24H:
        return {"eligible": False, "reason": "24h turnover outside 100k–10m USDT range"}

    # Bybit sends newest first. Exclude the currently forming hourly candle.
    rows = list(reversed(candles_newest_first))
    if rows:
        rows = rows[:-1]
    if len(rows) < 60:
        return {"eligible": False, "reason": "Not enough closed hourly candles"}

    try:
        closes = [float(row[4]) for row in rows]
        turnovers = [float(row[6]) for row in rows]
        if any(value < 0 for value in turnovers) or any(value <= 0 for value in closes):
            return {"eligible": False, "reason": "Invalid candle values"}
    except (ValueError, TypeError, IndexError):
        return {"eligible": False, "reason": "Invalid candle format"}

    baseline_values = turnovers[-168:] if len(turnovers) >= 168 else turnovers
    baseline = median(baseline_values)
    if baseline <= 0:
        return {"eligible": False, "reason": "Zero hourly turnover baseline"}

    last5 = turnovers[-5:]
    last3 = turnovers[-3:]
    previous48 = turnovers[-54:-6]
    avg5_multiple = (sum(last5) / len(last5)) / baseline
    last3_multiples = [value / baseline for value in last3]
    previous_hot_hours = sum(value >= HOT_MULTIPLE * baseline for value in previous48)
    recent_hot_hours = sum(value >= HOT_MULTIPLE * baseline for value in turnovers[-6:])
    growth_turnover = sum(last5)
    price_change_pct = (closes[-1] / closes[-6] - 1.0) * 100.0

    checks = {
        "five_hour_average_at_least_5x": avg5_multiple >= FIVE_HOUR_AVG_MULTIPLE,
        "each_last_three_hours_at_least_2x": all(x >= HOT_MULTIPLE for x in last3_multiples),
        "previous_48h_was_normal": previous_hot_hours <= 6,
        "recent_burst_within_six_hours": 1 <= recent_hot_hours <= 6,
        "growth_turnover_at_least_200k": growth_turnover >= MIN_GROWTH_TURNOVER,
        "price_move_between_0_and_25_pct": 0.0 <= price_change_pct <= 25.0,
    }
    # Keep liquidity, an actual recent burst, a normal prior 48h baseline,
    # and a bounded positive price move mandatory. Permit one of the two
    # acceleration checks to miss narrowly: the configured entry score is 80,
    # not an all-six-filters requirement.
    mandatory = (
        "previous_48h_was_normal",
        "recent_burst_within_six_hours",
        "growth_turnover_at_least_200k",
        "price_move_between_0_and_25_pct",
    )
    score = round(100.0 * sum(1 for passed in checks.values() if passed) / len(checks))
    eligible = all(checks[name] for name in mandatory) and score >= 80
    failed = [name for name, passed in checks.items() if not passed]
    return {
        "eligible": eligible,
        "reason": "Hot-volume score >= 80 and mandatory checks passed" if eligible else "Failed: " + ", ".join(failed),
        "hourly_turnover_baseline_usdt": round(baseline, 2),
        "five_hour_average_multiple": round(avg5_multiple, 2),
        "last_three_hour_multiples": [round(x, 2) for x in last3_multiples],
        "previous_48h_hot_hours": previous_hot_hours,
        "recent_six_hour_hot_hours": recent_hot_hours,
        "growth_window_turnover_usdt": round(growth_turnover, 2),
        "growth_window_price_change_pct": round(price_change_pct, 2),
        "checks": checks,
    }


async def _get_json(client: httpx.AsyncClient, path: str, params: dict[str, str]) -> dict:
    response = await client.get(f"{BASE}{path}", params=params)
    response.raise_for_status()
    payload = response.json()
    if payload.get("retCode") != 0:
        raise ValueError(str(payload.get("retMsg", "Bybit API error")))
    return payload.get("result", {})


@router.get("/api/v1/futures/paper/scan")
async def scan_futures_paper(limit: int = Query(500, ge=1, le=MAX_SCAN_PAIRS)):
    """Return research candidates only. This endpoint does not open PAPER positions."""
    global _cache
    now = time.time()
    if _cache and now - _cache[0] < SCAN_TTL_SECONDS and _cache[1].get("limit") == limit:
        return _cache[1]

    try:
        async with httpx.AsyncClient(
            timeout=25.0, headers={"User-Agent": "HAN-INVEST-Futures-PAPER/1.0"}
        ) as client:
            instruments, tickers = await asyncio.gather(
                _get_json(client, "/v5/market/instruments-info", {
                    "category": "linear", "limit": "1000"
                }),
                _get_json(client, "/v5/market/tickers", {"category": "linear"}),
            )
            tradable = {
                item.get("symbol"): item
                for item in instruments.get("list", [])
                if item.get("status") == "Trading"
                and item.get("settleCoin") == "USDT"
                and item.get("contractType") == "LinearPerpetual"
            }
            eligible_tickers = []
            for ticker in tickers.get("list", []):
                symbol = ticker.get("symbol")
                try:
                    turnover = float(ticker.get("turnover24h") or 0)
                except (TypeError, ValueError):
                    continue
                if symbol in tradable and MIN_TURNOVER_24H <= turnover <= MAX_TURNOVER_24H:
                    eligible_tickers.append((ticker, turnover))
            selected = sorted(eligible_tickers, key=lambda pair: pair[1], reverse=True)[:limit]

            semaphore = asyncio.Semaphore(6)

            async def inspect(pair):
                ticker, turnover = pair
                async with semaphore:
                    try:
                        kline = await _get_json(client, "/v5/market/kline", {
                            "category": "linear", "symbol": ticker["symbol"],
                            "interval": "60", "limit": "200",
                        })
                        candles = kline.get("list", [])
                        result = evaluate_hot_volume(candles, turnover)
                        checks = result.get("checks", {})
                        score = round(100.0 * sum(1 for passed in checks.values() if passed) / max(1, len(checks)))
                        return {
                            "symbol": ticker["symbol"],
                            "eligible": bool(result.get("eligible")),
                            "eligibility_reason": result.get("reason", ""),
                            "score": score,
                            "signal": "LONG" if result.get("eligible") else "WATCH",
                            "last_price": float(ticker.get("lastPrice") or 0),
                            "turnover_24h_usdt": round(turnover, 2),
                            "funding_rate": ticker.get("fundingRate"),
                            "next_funding_time": ticker.get("nextFundingTime"),
                            "volume_analysis": result,
                            **calculate_hourly_indicators(candles),
                            "change_1h_pct": round((float(candles[0][4]) / float(candles[1][4]) - 1.0) * 100.0, 2) if len(candles) > 1 and float(candles[1][4]) > 0 else None,
                            "paper_only": True,
                            "position_opened": False,
                            "cooldown_check": "CHECKED_BEFORE_PAPER_ENTRY",
                        }
                    except (httpx.HTTPError, ValueError, TypeError, KeyError):
                        return None

            inspected = [item for item in await asyncio.gather(*(inspect(pair) for pair in selected)) if item]
            inspected.sort(
                key=lambda item: (item["score"], item["turnover_24h_usdt"]),
                reverse=True,
            )
            candidates_count = sum(1 for item in inspected if item["eligible"])
            payload = {
                "mode": "PAPER",
                "market": "Bybit USDT Linear Perpetual",
                "source": "Bybit public market data",
                "real_orders_enabled": False,
                "scanned_pairs": len(selected),
                "candidates_count": candidates_count,
                "scan_interval_seconds": SCAN_TTL_SECONDS,
                "updated_at": datetime.now(timezone.utc).isoformat(),
                "candidates": inspected,
                "notice": (
                    "Сканер формирует кандидатов. Перед каждым PAPER-входом "
                    "сервер проверяет запрет повторной сделки по журналу за 12 часов."
                ),
                "limit": limit,
            }
            _cache = (time.time(), payload)
            return payload
    except (httpx.HTTPError, ValueError, TypeError, KeyError) as exc:
        raise HTTPException(
            status_code=503, detail="Данные Bybit USDT Futures временно недоступны."
        ) from exc
