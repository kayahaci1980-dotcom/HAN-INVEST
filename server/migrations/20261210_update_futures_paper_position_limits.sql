-- Align isolated Bybit Futures PAPER account with the requested 10 x 1,000 USDT plan.
-- Existing Spot PAPER tables and real exchange order paths are untouched.
alter table public.futures_paper_positions
    drop constraint if exists futures_paper_positions_margin_usdt_check;
alter table public.futures_paper_positions
    add constraint futures_paper_positions_margin_usdt_check
    check (margin_usdt > 0 and margin_usdt <= 1000);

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
       or p_notional_usdt <= 0 or p_margin_usdt <= 0 or p_margin_usdt > 1000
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
    if v_open_count >= 10 then raise exception 'Futures PAPER maximum open positions reached'; end if;
    if v_open_risk + p_planned_risk_usdt > 1000 then raise exception 'Futures PAPER portfolio risk cap exceeded'; end if;
    if v_open_margin + p_margin_usdt > 9500 then raise exception 'Futures PAPER margin reserve would be breached'; end if;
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
revoke all on function public.futures_paper_open_position(text,numeric,numeric,numeric,numeric,integer,numeric,numeric,numeric,numeric,numeric,numeric) from public, anon, authenticated;
grant execute on function public.futures_paper_open_position(text,numeric,numeric,numeric,numeric,integer,numeric,numeric,numeric,numeric,numeric,numeric) to service_role;
