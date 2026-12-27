-- Great-circle distance in km. Used by dispatch to pick the nearest rider inside the database.
create function haversine_km(lat1 double precision, lng1 double precision, lat2 double precision, lng2 double precision)
returns double precision language sql immutable as $$
  select 2 * 6371.0088 * asin(sqrt(least(1.0,
    power(sin(radians(lat2 - lat1) / 2), 2) +
    cos(radians(lat1)) * cos(radians(lat2)) * power(sin(radians(lng2 - lng1) / 2), 2))))
$$;

create table actors (
  id uuid primary key,
  role text not null check (role in ('customer', 'restaurant', 'rider', 'admin')),
  name text not null,
  lat double precision,
  lng double precision,
  created_at timestamptz not null default now()
);

create table riders (
  id uuid primary key references actors (id),
  capacity int not null default 2 check (capacity > 0),
  active_load int not null default 0,
  -- last line of defence: Postgres itself refuses to overbook a rider
  constraint load_within_capacity check (active_load >= 0 and active_load <= capacity)
);

-- One row per rider (latest position only). UNLOGGED = no WAL, fillfactor leaves room for HOT updates.
-- Deliberately no secondary indexes so every ping is a cheap in-place update.
create unlogged table rider_locations (
  rider_id uuid primary key references riders (id),
  lat double precision not null,
  lng double precision not null,
  updated_at timestamptz not null default now()
) with (fillfactor = 70);

create table orders (
  id uuid primary key,
  customer_id uuid not null references actors (id),
  restaurant_id uuid not null references actors (id),
  rider_id uuid references riders (id),
  status text not null check (status in ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED')),
  payment_status text not null default 'PENDING',
  total numeric(12, 2) not null,
  items jsonb not null default '[]',
  pickup_lat double precision not null,
  pickup_lng double precision not null,
  dropoff_lat double precision not null,
  dropoff_lng double precision not null,
  idempotency_key text,
  request_hash text,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  accepted_at timestamptz,
  ready_at timestamptz,
  assigned_at timestamptz,
  picked_up_at timestamptz,
  delivered_at timestamptz,
  cancelled_at timestamptz,
  constraint orders_idempotency unique (customer_id, idempotency_key)
);
create index orders_customer on orders (customer_id, created_at desc);
create index orders_restaurant on orders (restaurant_id, created_at desc);
create index orders_active_rider on orders (rider_id) where status in ('READY', 'PICKED_UP');
create index orders_unassigned_ready on orders (ready_at) where status = 'READY' and rider_id is null;

create table offers (
  id uuid primary key,
  order_id uuid not null references orders (id),
  rider_id uuid not null references riders (id),
  status text not null check (status in ('PENDING', 'ACCEPTED', 'EXPIRED', 'REJECTED', 'CANCELLED')),
  distance_km double precision,
  expires_at timestamptz not null,
  created_at timestamptz not null default now(),
  responded_at timestamptz
);
-- The core double-assignment guard: at most one live (pending or accepted) offer per order.
create unique index one_live_offer_per_order on offers (order_id) where status in ('PENDING', 'ACCEPTED');
create index offers_rider_pending on offers (rider_id) where status = 'PENDING';
create index offers_order on offers (order_id);

create table order_events (
  id bigserial primary key,
  order_id uuid not null references orders (id),
  type text not null,
  data jsonb not null default '{}',
  created_at timestamptz not null default now()
);
create index order_events_order on order_events (order_id, id);

create table payment_events (
  id text primary key,
  order_id uuid not null,
  amount numeric(12, 2) not null,
  received_at timestamptz not null default now()
);

-- Postgres-backed work queue (FOR UPDATE SKIP LOCKED). Rows are deleted when done.
create table jobs (
  id bigserial primary key,
  type text not null,
  payload jsonb not null,
  run_at timestamptz not null default now(),
  attempts int not null default 0
);
create index jobs_due on jobs (run_at);
