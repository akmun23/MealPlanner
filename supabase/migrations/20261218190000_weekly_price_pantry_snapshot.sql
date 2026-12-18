-- Record the starting stock once, before either checkout RPC credits pantry lots.
-- Deploy this migration before the Edge context selector, then update Android.
-- Older clients can ignore the additional response field.
-- Deliberately leave old purchases NULL: their prior stock cannot be recovered.
alter table public.shopping_product_overrides
    add column pantry_before_first_purchase numeric
    check (pantry_before_first_purchase >= 0 and pantry_before_first_purchase < 'Infinity'::numeric);

create function private.capture_weekly_purchase_stock()
returns trigger language plpgsql security invoker set search_path = ''
as $$
begin
    if tg_op = 'UPDATE' then
        if (old.household_id, old.weekly_plan_id, old.ingredient_id) =
           (new.household_id, new.weekly_plan_id, new.ingredient_id)
           and (old.purchased_amount_base is not null or old.pantry_before_first_purchase is not null)
        then
            -- The upsert serializes competing first purchases on the unique
            -- week/ingredient row. Preserve the winner, including a legacy NULL.
            new.pantry_before_first_purchase := old.pantry_before_first_purchase;
            return new;
        end if;
    end if;
    new.pantry_before_first_purchase := null;
    if new.purchased_amount_base is not null then
        select coalesce((select p.amount_base from public.pantry_items p
            where p.household_id = new.household_id and p.ingredient_id = new.ingredient_id), 0)
          into new.pantry_before_first_purchase;
        if not (new.pantry_before_first_purchase >= 0 and new.pantry_before_first_purchase < 'Infinity'::numeric) then
            new.pantry_before_first_purchase := null;
        end if;
    end if;
    return new;
end;
$$;
revoke all on function private.capture_weekly_purchase_stock() from public, anon, authenticated;
create trigger capture_weekly_purchase_stock
    before insert or update on public.shopping_product_overrides
    for each row execute function private.capture_weekly_purchase_stock();
