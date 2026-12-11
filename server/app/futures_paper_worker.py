"""Background monitor and opt-in auto-entry for isolated Bybit Futures PAPER.

This worker only records virtual positions in Supabase. It never submits exchange
orders. Both FUTURES_PAPER_WORKER_ENABLED and the DB account enabled flag must
be true before any automatic PAPER entry or position monitoring occurs.
"""
from __future__ import annotations

import asyncio
import logging
import os
import time
from datetime import datetime, timezone
from decimal import Decimal, ROUND_DOWN, ROUND_UP
from typing import Any
from uuid import UUID

import asyncpg
import httpx

from app.futures_market import scan_futures_paper
from app.futures_paper import (
    build_risk_plan,
    calculate_isolated_long_liquidation_price,
    calculate_long_stop_from_hourly_candles,
    fetch_bybit_risk_tiers,
)
from app.futures_paper_ledger import evaluate_long_exit

logger = logging.getLogger("han_invest.futures_paper_worker")
# Render's default root logging level can hide INFO diagnostics. Keep this
# worker's cycle and entry/exit records visible in Application Logs.
logger.setLevel(logging.INFO)
BYBIT_BASE = "https://api.bybit.com"
MONITOR_INTERVAL_SECONDS = 30
SCAN_INTERVAL_SECONDS = 90
FEE_RATE_PER_SIDE = Decimal("0.00055")
COOLDOWN_HOURS = 12


def _database_url() -> str:
    value = os.getenv("DATABASE_URL", "").strip()
    if value.startswith("postgres://"):
        return "postgresql://" + value[len("postgres://"):]
    return value


async def _bybit_json(
    client: httpx.AsyncClient, path: str, params: dict[str, str]
) -> dict[str, Any]:
    """Fetch Bybit public data with bounded backoff on rate limits/transient errors."""
    last_error: Exception | None = None
    for attempt in range(4):
        try:
            response = await client.get(f"{BYBIT_BASE}{path}", params=params)
            if response.status_code == 429 or response.status_code >= 500:
                response.raise_for_status()
            response.raise_for_status()
            payload = response.json()
            if not isinstance(payload, dict):
                raise ValueError("Bybit returned an invalid response")
            ret_code = payload.get("retCode")
            if ret_code in (10006, 10016, 10018):
                raise httpx.HTTPStatusError(
                    f"Transient Bybit API error: {payload.get('retMsg', ret_code)}",
                    request=response.request,
                    response=response,
                )
            if ret_code != 0:
                raise ValueError(str(payload.get("retMsg", "Bybit API error")))
            return payload.get("result") or {}
        except (httpx.TimeoutException, httpx.NetworkError, httpx.HTTPStatusError) as exc:
            last_error = exc
            status = exc.response.status_code if isinstance(exc, httpx.HTTPStatusError) else None
            if isinstance(exc, httpx.HTTPStatusError) and status not in (429, 500, 502, 503, 504):
                raise
            if attempt < 3:
                retry_after = None
                if isinstance(exc, httpx.HTTPStatusError):
                    retry_after = exc.response.headers.get("Retry-After")
                try:
                    delay = max(float(retry_after), 2.0 * (attempt + 1)) if retry_after else 2.0 * (attempt + 1)
                except (TypeError, ValueError):
                    delay = 2.0 * (attempt + 1)
                logger.warning("Bybit temporary limit/error on %s; retry %s/3 in %.1fs",
                               path, attempt + 1, delay)
                await asyncio.sleep(min(delay, 15.0))
    if last_error is not None:
        raise last_error
    raise httpx.HTTPError("Bybit request failed")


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


def _floor_to_step(value: Decimal, step: Decimal) -> Decimal:
    if step <= 0:
        raise ValueError("Bybit quantity step is invalid")
    return (value / step).to_integral_value(rounding=ROUND_DOWN) * step


async def open_candidates_once(
    pool: asyncpg.Pool,
    client: httpx.AsyncClient,
    scan_result: dict[str, Any] | None = None,
) -> dict[str, int]:
    """Open eligible virtual LONGs after live stop, tier, cooldown and risk checks."""
    account = await pool.fetchrow(
        """select enabled, initial_balance_usdt, cash_balance_usdt
           from public.futures_paper_account where id = 1"""
    )
    if not account or not account["enabled"]:
        return {"enabled": 0, "candidates": 0, "opened": 0}

    scan = scan_result if scan_result is not None else await scan_futures_paper(limit=500)
    scanned = scan.get("candidates") or []
    # The scanner includes WATCH rows for diagnostics. Only an explicit,
    # positively eligible LONG may ever become a virtual PAPER position.
    candidates = [
        item for item in scanned
        if item.get("eligible") is True and item.get("signal") == "LONG"
    ]
    rejected_reasons: dict[str, int] = {}
    for item in scanned:
        if item not in candidates:
            reason = str(item.get("eligibility_reason") or "Not eligible LONG")
            rejected_reasons[reason] = rejected_reasons.get(reason, 0) + 1
    logger.warning(
        "Futures PAPER scan summary: scanned=%s eligible_LONG=%s watch_or_rejected=%s",
        scan.get("scanned_pairs", len(scanned)), len(candidates),
        len(scanned) - len(candidates),
    )
    if rejected_reasons:
        logger.info("Futures PAPER rejection reasons: %s", rejected_reasons)
    if not candidates:
        logger.info(
            "Futures PAPER no-entry: no eligible LONG signals; scanned_pairs=%s",
            scan.get("scanned_pairs", 0),
        )
        return {
            "enabled": 1, "candidates": 0, "opened": 0,
            "scanned": len(scanned), "rejected": len(scanned),
        }

    instruments, tickers = await asyncio.gather(
        _bybit_json(client, "/v5/market/instruments-info",
                    {"category": "linear", "limit": "1000"}),
        _bybit_json(client, "/v5/market/tickers", {"category": "linear"}),
    )
    specs = {
        item.get("symbol"): item
        for item in instruments.get("list") or []
        if item.get("status") == "Trading"
        and item.get("settleCoin") == "USDT"
        and item.get("contractType") == "LinearPerpetual"
    }
    marks: dict[str, Decimal] = {}
    for item in tickers.get("list") or []:
        try:
            mark = Decimal(str(item.get("markPrice") or "0"))
            if mark > 0:
                marks[item["symbol"]] = mark
        except (KeyError, ArithmeticError, ValueError):
            continue

    opened = 0
    skipped: dict[str, str] = {}
    for candidate in candidates:
        if opened >= 10:
            break
        symbol = str(candidate.get("symbol") or "").upper()
        spec = specs.get(symbol)
        mark = marks.get(symbol)
        if not spec or mark is None:
            skipped[symbol] = "Контракт отсутствует в списке торгуемых USDT Linear Perpetual Bybit."
            continue

        # The written rule blocks a symbol after any trade in the previous 12h.
        recent_trade = await pool.fetchval(
            """select exists(
                 select 1 from public.futures_paper_trades
                 where exchange = 'BYBIT' and symbol = $1
                   and event_type in ('OPEN', 'CLOSE')
                   and created_at > now() - ($2 * interval '1 hour')
               )""",
            symbol, COOLDOWN_HOURS,
        )
        if recent_trade:
            skipped[symbol] = "Символ в карантине после недавней сделки."
            continue

        try:
            kline = await _bybit_json(
                client, "/v5/market/kline",
                {"category": "linear", "symbol": symbol, "interval": "60", "limit": "40"},
            )
            stop_price, atr14 = calculate_long_stop_from_hourly_candles(
                kline.get("list") or [], float(mark)
            )
            tiers = await fetch_bybit_risk_tiers(symbol)
        except (httpx.HTTPError, ValueError, KeyError, TypeError) as exc:
            logger.info("Skip %s: market/risk inputs unavailable: %s", symbol, exc)
            skipped[symbol] = "Не удалось получить рыночные или риск-данные: " + str(exc)
            continue

        portfolio = await pool.fetchrow(
            """select count(*) as open_count,
                      coalesce(sum(planned_risk_usdt), 0) as open_risk,
                      coalesce(sum(margin_usdt), 0) as open_margin
               from public.futures_paper_positions where status = 'OPEN'"""
        )
        plan = build_risk_plan(
            entry_price=float(mark),
            stop_price=stop_price,
            atr=atr14,
            deposit_usdt=float(account["initial_balance_usdt"]),
            open_risk_usdt=float(portfolio["open_risk"]),
            open_margin_usdt=float(portfolio["open_margin"]),
            open_positions=int(portfolio["open_count"]),
            # Reserve the same 0.1% round-trip slippage used by the ledger check.
            slippage_round_trip=0.001,
            risk_tiers=tiers,
        )
        if not plan.accepted or plan.liquidation_check != "BYBIT_RISK_TIER_FORMULA":
            logger.info("Skip %s: risk plan rejected: %s", symbol, plan.reason)
            skipped[symbol] = "Проверка риска отклонена: " + str(plan.reason)
            continue

        lot = spec.get("lotSizeFilter") or {}
        price_filter = spec.get("priceFilter") or {}
        try:
            qty_step = Decimal(str(lot["qtyStep"]))
            min_qty = Decimal(str(lot.get("minOrderQty") or "0"))
            min_notional = Decimal(str(lot.get("minNotionalValue") or "0"))
            tick_size = Decimal(str(price_filter.get("tickSize") or "0"))
            entry = Decimal(str(mark))
            stop = Decimal(str(plan.stop_price))
            target = Decimal(str(plan.take_profit_price))
            quantity = _floor_to_step(Decimal(str(plan.notional_usdt)) / entry, qty_step)
            if tick_size > 0:
                # For LONG, round the stop UP (closer to entry) so tick rounding
                # never widens the planned loss. Keep take-profit rounded down.
                stop = (stop / tick_size).to_integral_value(rounding=ROUND_UP) * tick_size
                target = (target / tick_size).to_integral_value(rounding=ROUND_DOWN) * tick_size
        except (KeyError, ArithmeticError, ValueError) as exc:
            skipped[symbol] = "Некорректные параметры количества/цены: " + str(exc)
            continue
        notional = quantity * entry
        if quantity < min_qty or notional < min_notional or quantity <= 0:
            skipped[symbol] = (
                f"Размер ниже минимума Bybit: qty={quantity} min_qty={min_qty} "
                f"notional={notional} min_notional={min_notional}"
            )
            continue
        margin = notional / Decimal(plan.leverage)
        entry_fee = notional * FEE_RATE_PER_SIDE
        exit_fee_at_stop = quantity * stop * FEE_RATE_PER_SIDE
        slippage_reserve = notional * Decimal("0.001")
        actual_risk = quantity * (entry - stop) + entry_fee + exit_fee_at_stop + slippage_reserve
        if margin > Decimal("1000") or actual_risk > Decimal("1.00"):
            skipped[symbol] = (
                f"Превышен лимит PAPER риска/маржи: margin={margin} risk={actual_risk}"
            )
            continue
        if float(stop) >= float(entry) or float(target) <= float(entry):
            skipped[symbol] = (
                f"Некорректные уровни: entry={entry} stop={stop} target={target}"
            )
            continue

        tier = next((item for item in tiers if int(item["id"]) == plan.risk_tier_id), None)
        if not tier:
            skipped[symbol] = f"Не найден уровень риска Bybit id={plan.risk_tier_id}"
            continue
        try:
            liquidation = calculate_isolated_long_liquidation_price(
                entry_price=float(entry),
                quantity=float(quantity),
                leverage=plan.leverage,
                maintenance_margin_rate=float(tier["maintenance_margin_rate"]),
                mm_deduction=float(tier["mm_deduction"]),
                fee_rate_per_side=float(FEE_RATE_PER_SIDE),
            )
        except ValueError as exc:
            skipped[symbol] = "Ошибка расчёта ликвидации: " + str(exc)
            continue
        if liquidation >= float(stop) - 0.5 * atr14:
            skipped[symbol] = (
                f"Недостаточный буфер ликвидации: liquidation={liquidation} "
                f"stop={stop} atr14={atr14}"
            )
            continue

        if float(account["cash_balance_usdt"]) < float(margin + entry_fee):
            skipped[symbol] = (
                f"Недостаточно PAPER-баланса: cash={account['cash_balance_usdt']} "
                f"required={margin + entry_fee}"
            )
            continue

        try:
            position_id = await pool.fetchval(
                """select public.futures_paper_open_position(
                    $1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12
                )""",
                symbol, quantity, entry, stop, target, plan.leverage, notional,
                margin, actual_risk, Decimal(str(tier["maintenance_margin_rate"])),
                Decimal(str(liquidation)), slippage_reserve,
            )
        except asyncpg.PostgresError as exc:
            logger.info("PAPER entry rejected by atomic ledger for %s: %s", symbol, exc)
            skipped[symbol] = "База данных отклонила открытие: " + str(exc)
            continue
        opened += 1
        logger.info(
            "Opened Futures PAPER LONG %s id=%s entry=%s stop=%s target=%s "
            "qty=%s leverage=%sx risk=%s",
            symbol, position_id, entry, stop, target, quantity, plan.leverage, actual_risk,
        )
        account = await pool.fetchrow(
            """select enabled, initial_balance_usdt, cash_balance_usdt
               from public.futures_paper_account where id = 1"""
        )
    logger.info("Futures PAPER entry cycle complete: eligible=%s opened=%s risk_or_market_skips=%s",
                len(candidates), opened, len(skipped))
    return {
        "enabled": 1, "candidates": len(candidates), "opened": opened,
        "scanned": len(scanned), "rejected": len(scanned) - len(candidates),
        "skipped": skipped,
    }


async def monitor_once(pool: asyncpg.Pool, client: httpx.AsyncClient) -> dict[str, int]:
    account = await pool.fetchrow(
        "select enabled from public.futures_paper_account where id = 1"
    )
    if not account:
        return {"enabled": 0, "monitored": 0, "closed": 0}

    # Emergency stop disables only new entries. Existing positions must still
    # be monitored for Stop Loss / Take Profit until they are closed.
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
        logger.warning(
            "Futures PAPER WORKER STARTED and connected to Supabase; "
            "auto-entry requires DB account enabled=true; REAL_ORDERS=false"
        )
        async with httpx.AsyncClient(
            timeout=25.0,
            headers={"User-Agent": "HAN-INVEST-Futures-PAPER/1.0"},
        ) as client:
            last_scan = 0.0
            while True:
                cycle_started = time.monotonic()
                if cycle_started - last_scan >= SCAN_INTERVAL_SECONDS:
                    last_scan = cycle_started
                    try:
                        logger.warning("Futures PAPER cycle started: limit=500 interval=%ss", SCAN_INTERVAL_SECONDS)
                        scan_started = time.monotonic()
                        scan_result = await scan_futures_paper(limit=500)
                        scan_elapsed = round(time.monotonic() - scan_started, 2)
                        logger.warning(
                            "Futures PAPER market scan completed: scanned=%s candidates=%s elapsed_seconds=%s",
                            scan_result.get("scanned_pairs"),
                            scan_result.get("candidates_count"),
                            scan_elapsed,
                        )
                        result = await open_candidates_once(pool, client, scan_result)
                        logger.warning("Futures PAPER auto-entry: %s", result)
                    except asyncio.CancelledError:
                        raise
                    except Exception:
                        logger.exception("Futures PAPER scan/entry cycle failed")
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
