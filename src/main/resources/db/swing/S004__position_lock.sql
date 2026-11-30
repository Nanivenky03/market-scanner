-- S004: the owner can lock a holding so that the strategy never sells it by itself, and a stock the owner buys from the screen is left alone by the strategy's sales for a while; only the owner's own orders sell it then.

ALTER TABLE swing.sim_position ADD COLUMN auto_sell_locked BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE swing.sim_position ADD COLUMN strategy_sell_hold_until DATE;
COMMENT ON COLUMN swing.sim_position.strategy_sell_hold_until IS 'Set when the owner opens the position by a buy from the screen: the strategy plans and sends no sale of it before this date (its sell signals are skipped as NEW_MANUAL_BUY), the owner''s own sales still work.';
COMMENT ON COLUMN swing.sim_position.auto_sell_locked IS 'TRUE while the owner has locked the holding: the strategy plans and sends no sale of it (its sell signals are skipped as LOCKED_BY_OWNER); the owner''s own sales still work.';
