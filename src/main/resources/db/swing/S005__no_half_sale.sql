-- S005: the profit booking is one sale only: 10% of the holding the first time the gain reaches 200%. The second sale (half of the rest on the first close below the 50-day average) is removed; the 100-day exit after the big profit stays.
-- The rules version goes up because the rules changed.

UPDATE swing.strategy_config SET rules_json = rules_json - 'half_fraction', current_version = current_version + 1, updated_at = now() WHERE strategy_code = 'TREND_MOMENTUM';
