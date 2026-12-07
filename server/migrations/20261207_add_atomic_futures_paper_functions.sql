-- Atomic database operations for the isolated Bybit Futures PAPER ledger.
-- All functions are service_role-only. No exchange order execution is performed.
create or replace function public.futures_paper_open_position(
    p_symbol text,
    p_quantity numeric,
    p_entry_price numeric,
    p_stop_loss numeric,
    p_take_profit numeric,
    p_leverage integer,
    p_notional_usdt numeric,
    p_margin_usdt numeric,
    p_planned_risk_usdt numeric,
    p_maintenance_margin_rate numeric,
    p_estimated_liquidation_price numeric,
    p_slippage_reserve_usdt numeric default 0
) returns uuid
language plpgsql security definer set search_path = public
as $$
declare
    v_account public.futures_paper_account%rowtype;
    v_position_id uuid;
    v_open_count integer;
    v_open_risk numeric;
    v_open_margin numeric;
    v_entry_fee numeric;
begin
    if p_symbol is null or length(trim(p_symbol)) = 0
       or p_quantity <= 0 or p_entry_price <= 0 or p_stop_loss <= 0
       or p_take_profit <= p_entry_price or p_stop_loss >= p_entry_price
       or p_leverage < 1 or p_leverage > 5
       or p_notional_usdt <= 0 or p_margin_usdt <= 0 or p_margin_usdt > 500
       or p_planned_risk_usdt <= 0 or p_planned_risk_usdt > 100
       or p_maintenance_margin_rate is null
       or p_maintenance_margin_rate < 0
       or p_slippage_reserve_usdt < 0 then
        raise exception 'Invalid Futures PAPER position parameters';
    end if;
    perform pg_advisory_xact_lock(hashtext('futures_paper_portfolio'));
    select * into v_account from public.futures_paper_account where id = 1 for update;
    if not found then raise exception 'Futures PAPER account is missing'; end if;
    if not v_account.enabled then raise exception 'Futures PAPER account is disabled'; end if;

    select count(*), coalesce(sum(planned_risk_usdt), 0), coalesce(sum(margin_usdt), 0)
      into v_open_count, v_open_risk, v_open_margin
      from public.futures_paper_positions where status = 'OPEN';
    if v_open_count >= 20 then raise exception 'Futures PAPER maximum open positions reached'; end if;
    if v_open_risk + p_planned_risk_usdt > 500 then raise exception 'Futures PAPER portfolio risk cap exceeded'; end if;
    if v_open_margin + p_margin_usdt > 8000 then raise exception 'Futures PAPER margin reserve would be breached'; end if;
    if v_account.cash_balance_usdt < p_margin_usdt then raise exception 'Insufficient Futures PAPER free cash for margin'; end if;
    if exists (
        select 1 from public.futures_paper_positions
        where exchange = 'BYBIT' and category = 'linear'
          and symbol = upper(trim(p_symbol)) and status = 'OPEN'
    ) then raise exception 'An open Futures PAPER position already exists for this symbol'; end if;
    if exists (
        select 1 from public.futures_paper_cooldowns
        where exchange = 'BYBIT' and category = 'linear'
          and symbol = upper(trim(p_symbol)) and blocked_until > now()
    ) then raise exception 'Futures PAPER symbol is in cooldown'; end if;

    v_entry_fee := p_notional_usdt * 0.00055;
    if v_account.cash_balance_usdt < p_margin_usdt + v_entry_fee then
        raise exception 'Insufficient Futures PAPER cash for margin and entry fee';
    end if;
    insert into public.futures_paper_positions (
        symbol, quantity, entry_price, mark_price, stop_loss, take_profit,
        leverage, notional_usdt, margin_usdt, planned_risk_usdt,
        estimated_liquidation_price, maintenance_margin_rate,
        entry_fee_usdt, slippage_reserve_usdt, peak_price
    ) values (
        upper(trim(p_symbol)), p_quantity, p_entry_price, p_entry_price,
        p_stop_loss, p_take_profit, p_leverage, p_notional_usdt, p_margin_usdt,
        p_planned_risk_usdt, p_estimated_liquidation_price,
        p_maintenance_margin_rate, v_entry_fee, p_slippage_reserve_usdt,
        p_entry_price
    ) returning id into v_position_id;

    update public.futures_paper_account
       set cash_balance_usdt = cash_balance_usdt - p_margin_usdt - v_entry_fee,
           fees_paid_usdt = fees_paid_usdt + v_entry_fee, updated_at = now()
     where id = 1;
    insert into public.futures_paper_trades (
        position_id, event_type, symbol, direction, price, quantity,
        value_usdt, fee_usdt, reason
    ) values (
        v_position_id, 'OPEN', upper(trim(p_symbol)), 'LONG', p_entry_price,
        p_quantity, p_notional_usdt, v_entry_fee, 'Futures PAPER entry'
    );
    return v_position_id;
end;
$$;

create or replace function public.futures_paper_close_position(
    p_position_id uuid, p_close_price numeric, p_close_reason text,
    p_funding_paid_usdt numeric default 0
) returns numeric
language plpgsql security definer set search_path = public
as $$
declare
    v_position public.futures_paper_positions%rowtype;
    v_exit_fee numeric;
    v_gross_pnl numeric;
    v_net_pnl numeric;
begin
    if p_close_price <= 0 or p_funding_paid_usdt < 0
       or p_close_reason is null or length(trim(p_close_reason)) = 0 then
        raise exception 'Invalid Futures PAPER close parameters';
    end if;
    perform pg_advisory_xact_lock(hashtext('futures_paper_portfolio'));
    perform 1 from public.futures_paper_account where id = 1 for update;
    select * into v_position from public.futures_paper_positions
     where id = p_position_id and status = 'OPEN' for update;
    if not found then raise exception 'Open Futures PAPER position was not found'; end if;

    v_exit_fee := p_close_price * v_position.quantity * 0.00055;
    v_gross_pnl := (p_close_price - v_position.entry_price) * v_position.quantity;
    v_net_pnl := v_gross_pnl - v_position.entry_fee_usdt - v_exit_fee
                 - p_funding_paid_usdt - v_position.slippage_reserve_usdt;

    update public.futures_paper_positions
       set status = 'CLOSED', mark_price = p_close_price, close_price = p_close_price,
           close_reason = trim(p_close_reason), closed_at = now(),
           exit_fee_usdt = v_exit_fee, funding_paid_usdt = p_funding_paid_usdt,
           unrealized_pnl_usdt = 0, realized_pnl_usdt = v_net_pnl, updated_at = now()
     where id = p_position_id;
    update public.futures_paper_account
       set cash_balance_usdt = cash_balance_usdt + v_position.margin_usdt
                               + v_gross_pnl - v_exit_fee - p_funding_paid_usdt,
           realized_pnl_usdt = realized_pnl_usdt + v_net_pnl,
           fees_paid_usdt = fees_paid_usdt + v_exit_fee, updated_at = now()
     where id = 1;
    insert into public.futures_paper_trades (
        position_id, event_type, symbol, direction, price, quantity,
        value_usdt, fee_usdt, funding_usdt, pnl_usdt, reason
    ) values (
        p_position_id, 'CLOSE', v_position.symbol, 'LONG', p_close_price,
        v_position.quantity, p_close_price * v_position.quantity,
        v_exit_fee, p_funding_paid_usdt, v_net_pnl, trim(p_close_reason)
    );
    if v_net_pnl < 0 then
        insert into public.futures_paper_cooldowns (
            exchange, category, symbol, blocked_until, last_close_reason,
            last_realized_pnl_usdt, updated_at
        ) values (
            'BYBIT', 'linear', v_position.symbol, now() + interval '12 hours',
            trim(p_close_reason), v_net_pnl, now()
        )
        on conflict (exchange, category, symbol) do update
           set blocked_until = excluded.blocked_until,
               last_close_reason = excluded.last_close_reason,
               last_realized_pnl_usdt = excluded.last_realized_pnl_usdt,
               updated_at = now();
    end if;
    return v_net_pnl;
end;
$$;

create or replace function public.futures_paper_mark_position(
    p_position_id uuid, p_mark_price numeric
) returns numeric
language plpgsql security definer set search_path = public
as $$
declare
    v_position public.futures_paper_positions%rowtype;
    v_unrealized numeric;
begin
    if p_mark_price <= 0 then raise exception 'Mark price must be positive'; end if;
    select * into v_position from public.futures_paper_positions
     where id = p_position_id and status = 'OPEN' for update;
    if not found then raise exception 'Open Futures PAPER position was not found'; end if;
    v_unrealized := (p_mark_price - v_position.entry_price) * v_position.quantity
                    - v_position.entry_fee_usdt
                    - (p_mark_price * v_position.quantity * 0.00055)
                    - v_position.funding_paid_usdt - v_position.slippage_reserve_usdt;
    update public.futures_paper_positions
       set mark_price = p_mark_price, peak_price = greatest(peak_price, p_mark_price),
           unrealized_pnl_usdt = v_unrealized, updated_at = now()
     where id = p_position_id;
    return v_unrealized;
end;
$$;

revoke all on function public.futures_paper_open_position(text,numeric,numeric,numeric,numeric,integer,numeric,numeric,numeric,numeric,numeric,numeric) from public, anon, authenticated;
revoke all on function public.futures_paper_close_position(uuid,numeric,text,numeric) from public, anon, authenticated;
revoke all on function public.futures_paper_mark_position(uuid,numeric) from public, anon, authenticated;
grant execute on function public.futures_paper_open_position(text,numeric,numeric,numeric,numeric,integer,numeric,numeric,numeric,numeric,numeric,numeric) to service_role;
grant execute on function public.futures_paper_close_position(uuid,numeric,text,numeric) to service_role;
grant execute on function public.futures_paper_mark_position(uuid,numeric) to service_role;
