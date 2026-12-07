-- Isolated Bybit USDT perpetual Futures PAPER ledger.
-- Does not alter existing Spot PAPER tables or balances.
create table if not exists public.futures_paper_account (
    id smallint primary key default 1 check (id = 1),
    initial_balance_usdt numeric(20,8) not null default 10000 check (initial_balance_usdt > 0),
    cash_balance_usdt numeric(20,8) not null default 10000 check (cash_balance_usdt >= 0),
    realized_pnl_usdt numeric(20,8) not null default 0,
    fees_paid_usdt numeric(20,8) not null default 0,
    enabled boolean not null default false,
    updated_at timestamptz not null default now()
);
insert into public.futures_paper_account (id, initial_balance_usdt, cash_balance_usdt)
values (1, 10000, 10000)
on conflict (id) do nothing;

create table if not exists public.futures_paper_positions (
    id uuid primary key default gen_random_uuid(),
    exchange text not null default 'BYBIT',
    category text not null default 'linear' check (category = 'linear'),
    symbol text not null,
    direction text not null default 'LONG' check (direction = 'LONG'),
    status text not null default 'OPEN' check (status in ('OPEN','CLOSED')),
    quantity numeric(30,12) not null check (quantity > 0),
    entry_price numeric(30,12) not null check (entry_price > 0),
    mark_price numeric(30,12) not null check (mark_price > 0),
    stop_loss numeric(30,12) not null check (stop_loss > 0),
    take_profit numeric(30,12) not null check (take_profit > 0),
    leverage smallint not null check (leverage between 1 and 5),
    notional_usdt numeric(20,8) not null check (notional_usdt > 0),
    margin_usdt numeric(20,8) not null check (margin_usdt > 0 and margin_usdt <= 500),
    planned_risk_usdt numeric(20,8) not null check (planned_risk_usdt > 0 and planned_risk_usdt <= 100),
    estimated_liquidation_price numeric(30,12),
    maintenance_margin_rate numeric(12,10),
    entry_fee_usdt numeric(20,8) not null default 0,
    exit_fee_usdt numeric(20,8) not null default 0,
    funding_paid_usdt numeric(20,8) not null default 0,
    slippage_reserve_usdt numeric(20,8) not null default 0,
    unrealized_pnl_usdt numeric(20,8) not null default 0,
    peak_price numeric(30,12) not null,
    opened_at timestamptz not null default now(),
    closed_at timestamptz,
    close_price numeric(30,12),
    close_reason text,
    realized_pnl_usdt numeric(20,8),
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now(),
    check ((status = 'OPEN' and closed_at is null and close_price is null)
        or (status = 'CLOSED' and closed_at is not null and close_price is not null))
);
create unique index if not exists futures_paper_one_open_position_per_symbol
on public.futures_paper_positions (exchange, category, symbol)
where status = 'OPEN';
create index if not exists futures_paper_positions_opened_idx
on public.futures_paper_positions (status, opened_at desc);

create table if not exists public.futures_paper_trades (
    id bigint generated always as identity primary key,
    position_id uuid references public.futures_paper_positions(id) on delete restrict,
    event_type text not null check (event_type in ('OPEN','CLOSE','FUNDING','MARK_UPDATE')),
    exchange text not null default 'BYBIT',
    symbol text not null,
    direction text not null default 'LONG' check (direction = 'LONG'),
    price numeric(30,12) not null check (price > 0),
    quantity numeric(30,12) not null check (quantity > 0),
    value_usdt numeric(20,8) not null check (value_usdt >= 0),
    fee_usdt numeric(20,8) not null default 0 check (fee_usdt >= 0),
    funding_usdt numeric(20,8) not null default 0,
    pnl_usdt numeric(20,8),
    reason text not null,
    created_at timestamptz not null default now()
);
create index if not exists futures_paper_trades_symbol_time_idx
on public.futures_paper_trades (symbol, created_at desc);

create table if not exists public.futures_paper_cooldowns (
    exchange text not null default 'BYBIT',
    category text not null default 'linear',
    symbol text not null,
    blocked_until timestamptz not null,
    last_close_reason text not null,
    last_realized_pnl_usdt numeric(20,8),
    updated_at timestamptz not null default now(),
    primary key (exchange, category, symbol)
);

alter table public.futures_paper_account enable row level security;
alter table public.futures_paper_positions enable row level security;
alter table public.futures_paper_trades enable row level security;
alter table public.futures_paper_cooldowns enable row level security;
revoke all on public.futures_paper_account from anon, authenticated;
revoke all on public.futures_paper_positions from anon, authenticated;
revoke all on public.futures_paper_trades from anon, authenticated;
revoke all on public.futures_paper_cooldowns from anon, authenticated;
grant all on public.futures_paper_account to service_role;
grant all on public.futures_paper_positions to service_role;
grant all on public.futures_paper_trades to service_role;
grant all on public.futures_paper_cooldowns to service_role;
grant usage, select on sequence public.futures_paper_trades_id_seq to service_role;
