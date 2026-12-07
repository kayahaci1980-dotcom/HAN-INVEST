"""Background monitor for the isolated Bybit Futures PAPER ledger.

The worker never places exchange orders. It is opt-in and also requires the
database Futures PAPER account's enabled flag to be true. Candidate discovery
does not automatically create positions; entry sizing still needs verified
instrument risk tiers and a separately approved entry workflow.
"""
from __future__ import annotations

import asyncio
import logging
import os
import time
from datetime import datetime, timezone
from decimal import Decimal
from typing import Any

import asyncpg
import httpx

from app.futures_market import scan_futures_paper
from app.futures_paper_ledger import evaluate_long_exit

logger = logging.getLogger("han_invest.futures_paper_worker")
BYBIT_BASE = "https://api.bybit.com"
MONITOR_INTERVAL_SECONDS = 30
SCAN_INTERVAL_SECONDS = 900
FEE_RATE_PER_SIDE = Decimal("0.00055")


def _database_url() -> str:
    value = os.getenv("DATABASE_URL", "").strip()
    if value.startswith("postgres://"):
        return "postgresql://" + value[len("postgres://"):]
    return value


async def _bybit_json(
    client: httpx.AsyncClient, path: str, params: dict[str, str]
) -> dict[str, Any]:
    response = await client.get(f"{BYBIT_BASE}{path}", params=params)
    response.raise_for_status()
    payload = response.json()
    if not isinstance(payload, dict) or payload.get("retCode") != 0:
        raise ValueError("Bybit returned an invalid response")
    return payload.get("result") or {}


async def _funding_for_position(
    pool: asyncpg.Pool,
    client: httpx.AsyncClient,
    position: asyncpg.Record,
    mark_price: Decimal,
) -> None:
    last_ts = await pool.fetchval(
        """select coalesce(max(funding_time_ms), 0)
           from public.futures_paper_funding_events where position_id = $1""",
        position["id"],
    )
    opened_ms = int(position["opened_at"].timestamp() * 1000)
    start_ms = max(opened_ms, int(last_ts or 0) + 1)
    end_ms = int(time.time() * 1000)
    if start_ms >= end_ms:
        return

    history = await _bybit_json(
        client,
        "/v5/market/funding/history",
        {
            "category": "linear",
            "symbol": position["symbol"],
            "startTime": str(start_ms),
            "endTime": str(end_ms),
            "limit": "200",
        },
    )
    events = sorted(
        history.get("list") or [],
        key=lambda item: int(item.get("fundingRateTimestamp") or 0),
    )
    for event in events:
        timestamp = int(event.get("fundingRateTimestamp") or 0)
        if timestamp <= int(last_ts or 0):
            continue
        # Bybit funding history gives the rate/time, not the historical
        # settlement mark. Fetch the public 1-minute mark-price candle.
        candle_result = await _bybit_json(
            client,
            "/v5/market/mark-price-kline",
            {
                "category": "linear",
                "symbol": position["symbol"],
                "interval": "1",
                "start": str(timestamp),
                "end": str(timestamp + 60_000),
                "limit": "1",
            },
        )
        candles = candle_result.get("list") or []
        if not candles:
            logger.warning("Funding mark candle unavailable for %s at %s",
                           position["symbol"], timestamp)
            continue
        settlement_mark = Decimal(str(candles[0][4]))
        rate = Decimal(str(event["fundingRate"]))
        await pool.fetchval(
            "select public.futures_paper_apply_funding($1, $2, $3, $4)",
            position["id"], timestamp, rate, settlement_mark,
        )


async def monitor_once(pool: asyncpg.Pool, client: httpx.AsyncClient) -> dict[str, int]:
    account = await pool.fetchrow(
        "select enabled from public.futures_paper_account where id = 1"
    )
    if not account or not account["enabled"]:
        return {"enabled": 0, "monitored": 0, "closed": 0}

    positions = await pool.fetch(
        """select id, symbol, quantity, entry_price, mark_price, stop_loss,
                  take_profit, opened_at
           from public.futures_paper_positions
           where status = 'OPEN' order by opened_at"""
    )
    if not positions:
        return {"enabled": 1, "monitored": 0, "closed": 0}

    tickers = await _bybit_json(client, "/v5/market/tickers", {"category": "linear"})
    prices: dict[str, Decimal] = {}
    for item in tickers.get("list") or []:
        try:
            mark = Decimal(str(item.get("markPrice") or "0"))
            if mark > 0:
                prices[item["symbol"]] = mark
        except (KeyError, ValueError, ArithmeticError):
            continue

    monitored = 0
    closed = 0
    for position in positions:
        mark_price = prices.get(position["symbol"])
        if mark_price is None:
            logger.warning("No Bybit mark price for open paper position %s",
                           position["symbol"])
            continue
        monitored += 1
        await pool.fetchval(
            "select public.futures_paper_mark_position($1, $2)",
            position["id"], mark_price,
        )
        try:
            await _funding_for_position(pool, client, position, mark_price)
        except (httpx.HTTPError, ValueError, KeyError, TypeError, asyncpg.PostgresError):
            logger.exception("Funding sync failed for %s", position["symbol"])

        decision = evaluate_long_exit(
            mark_price=float(mark_price),
            stop_loss=float(position["stop_loss"]),
            take_profit=float(position["take_profit"]),
        )
        if decision.should_close:
            await pool.fetchval(
                "select public.futures_paper_close_position($1, $2, $3)",
                position["id"], mark_price, decision.close_reason,
            )
            closed += 1
            logger.info("Closed PAPER %s at %s: %s",
                        position["symbol"], mark_price, decision.close_reason)
    return {"enabled": 1, "monitored": monitored, "closed": closed}


async def futures_paper_worker() -> None:
    database_url = _database_url()
    if not database_url:
        logger.warning("Futures PAPER worker not started: DATABASE_URL is missing")
        return

    ssl: Any = "require" if ".supabase.co" in database_url else None
    pool: asyncpg.Pool | None = None
    try:
        pool = await asyncpg.create_pool(
            database_url, min_size=1, max_size=4, command_timeout=15, ssl=ssl
        )
        logger.info("Futures PAPER worker connected; account remains DB-controlled")
        async with httpx.AsyncClient(
            timeout=12.0,
            headers={"User-Agent": "HAN-INVEST-Futures-PAPER/1.0"},
        ) as client:
            last_scan = 0.0
            while True:
                cycle_started = time.monotonic()
                if cycle_started - last_scan >= SCAN_INTERVAL_SECONDS:
                    # Refresh candidate discovery only. No position is opened here.
                    # A scanner outage must not prevent stop/target monitoring.
                    last_scan = cycle_started
                    try:
                        await scan_futures_paper(limit=500)
                    except Exception:
                        logger.exception("Futures PAPER candidate scan failed")
                try:
                    result = await monitor_once(pool, client)
                    logger.info("Futures PAPER monitor: %s", result)
                except asyncio.CancelledError:
                    raise
                except Exception:
                    logger.exception("Futures PAPER monitor cycle failed")
                elapsed = time.monotonic() - cycle_started
                await asyncio.sleep(max(1.0, MONITOR_INTERVAL_SECONDS - elapsed))
    except asyncio.CancelledError:
        raise
    except (asyncpg.PostgresError, OSError, ValueError):
        logger.exception("Futures PAPER worker could not start")
    finally:
        if pool is not None:
            await pool.close()
