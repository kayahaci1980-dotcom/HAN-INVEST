-- Secure the Futures PAPER RPC surface and add idempotent Bybit funding settlement.
-- These functions execute with caller privileges; only service_role receives EXECUTE.
alter function public.futures_paper_open_position(text,numeric,numeric,numeric,numeric,integer,numeric,numeric,numeric,numeric,numeric,numeric) security invoker;
alter function public.futures_paper_mark_position(uuid,numeric) security invoker;

create table if not exists public.futures_paper_funding_events (
    position_id uuid not null references public.futures_paper_positions(id) on delete restrict,
    funding_time_ms bigint not null,
    funding_rate numeric(16,12) not null,
    mark_price numeric(30,12) not null check (mark_price > 0),
    funding_amount_usdt numeric(20,8) not null,
    created_at timestamptz not null default now(),
    primary key (position_id, funding_time_ms)
);
alter table public.futures_paper_funding_events enable row level security;
revoke all on public.futures_paper_funding_events from anon, authenticated;
grant all on public.futures_paper_funding_events to service_role;

create or replace function public.futures_paper_apply_funding(
    p_position_id uuid,
    p_funding_time_ms bigint,
    p_funding_rate numeric,
    p_mark_price numeric
) returns numeric
language plpgsql security invoker set search_path = public
as $$
declare
    v_position public.futures_paper_positions%rowtype;
    v_amount numeric;
    v_rows integer;
begin
    if p_funding_time_ms <= 0 or p_mark_price <= 0
       or abs(p_funding_rate) > 0.05 then
        raise exception 'Invalid Futures PAPER funding parameters';
    end if;
    perform pg_advisory_xact_lock(hashtext('futures_paper_portfolio'));
    perform 1 from public.futures_paper_account where id = 1 for update;
    select * into v_position from public.futures_paper_positions
      where id = p_position_id and status = 'OPEN' for update;
    if not found then raise exception 'Open Futures PAPER position was not found'; end if;

    v_amount := v_position.quantity * p_mark_price * p_funding_rate;
    insert into public.futures_paper_funding_events (
        position_id, funding_time_ms, funding_rate, mark_price, funding_amount_usdt
    ) values (
        p_position_id, p_funding_time_ms, p_funding_rate, p_mark_price, v_amount
    ) on conflict (position_id, funding_time_ms) do nothing;
    get diagnostics v_rows = row_count;
    if v_rows = 0 then return 0; end if;

    update public.futures_paper_positions
       set funding_paid_usdt = funding_paid_usdt + v_amount, updated_at = now()
     where id = p_position_id;
    update public.futures_paper_account
       set cash_balance_usdt = cash_balance_usdt - v_amount, updated_at = now()
     where id = 1;
    insert into public.futures_paper_trades (
        position_id, event_type, symbol, direction, price, quantity,
        value_usdt, fee_usdt, funding_usdt, reason
    ) values (
        p_position_id, 'FUNDING', v_position.symbol, 'LONG', p_mark_price,
        v_position.quantity, abs(v_amount), 0, v_amount,
        'Bybit historical funding settlement'
    );
    return v_amount;
end;
$$;

drop function if exists public.futures_paper_close_position(uuid,numeric,text,numeric);
create or replace function public.futures_paper_close_position(
    p_position_id uuid, p_close_price numeric, p_close_reason text
) returns numeric
language plpgsql security invoker set search_path = public
as $$
declare
    v_position public.futures_paper_positions%rowtype;
    v_exit_fee numeric;
    v_gross_pnl numeric;
    v_net_pnl numeric;
begin
    if p_close_price <= 0 or p_close_reason is null
       or length(trim(p_close_reason)) = 0 then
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
                 - v_position.funding_paid_usdt - v_position.slippage_reserve_usdt;

    update public.futures_paper_positions
       set status = 'CLOSED', mark_price = p_close_price, close_price = p_close_price,
           close_reason = trim(p_close_reason), closed_at = now(),
           exit_fee_usdt = v_exit_fee, unrealized_pnl_usdt = 0,
           realized_pnl_usdt = v_net_pnl, updated_at = now()
     where id = p_position_id;
    update public.futures_paper_account
       set cash_balance_usdt = cash_balance_usdt + v_position.margin_usdt
                               + v_gross_pnl - v_exit_fee,
           realized_pnl_usdt = realized_pnl_usdt + v_net_pnl,
           fees_paid_usdt = fees_paid_usdt + v_exit_fee, updated_at = now()
     where id = 1;
    insert into public.futures_paper_trades (
        position_id, event_type, symbol, direction, price, quantity,
        value_usdt, fee_usdt, funding_usdt, pnl_usdt, reason
    ) values (
        p_position_id, 'CLOSE', v_position.symbol, 'LONG', p_close_price,
        v_position.quantity, p_close_price * v_position.quantity,
        v_exit_fee, v_position.funding_paid_usdt, v_net_pnl, trim(p_close_reason)
    );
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
    return v_net_pnl;
end;
$$;

revoke all on function public.futures_paper_apply_funding(uuid,bigint,numeric,numeric) from public, anon, authenticated;
revoke all on function public.futures_paper_close_position(uuid,numeric,text) from public, anon, authenticated;
grant execute on function public.futures_paper_apply_funding(uuid,bigint,numeric,numeric) to service_role;
grant execute on function public.futures_paper_close_position(uuid,numeric,text) to service_role;
