-- V039: five-year daily candle history for backtesting (stocks, indices, ETFs), separate from stock_prices so
-- live logic and the nightly workflow never read or write it. Prices are as delivered by Angel One, which
-- adjusts them for splits and bonuses at pull time (verified 2026-11-23), so every symbol of a run is pulled in
-- the same session and pulled_at is stored; a symbol is pulled again after a new split or bonus.
CREATE TABLE historical_daily_candles (
    id          SERIAL PRIMARY KEY,
    symbol      TEXT             NOT NULL,
    exchange    TEXT             NOT NULL DEFAULT 'NSE',
    trade_date  DATE             NOT NULL,
    open_price  DOUBLE PRECISION NOT NULL,
    high_price  DOUBLE PRECISION NOT NULL,
    low_price   DOUBLE PRECISION NOT NULL,
    close_price DOUBLE PRECISION NOT NULL,
    volume      BIGINT           NOT NULL DEFAULT 0,
    is_index    BOOLEAN          NOT NULL DEFAULT FALSE,
    source      TEXT             NOT NULL,
    pulled_at   TEXT             NOT NULL,
    CONSTRAINT uq_historical_daily_candles UNIQUE (symbol, exchange, trade_date)
);
CREATE INDEX idx_historical_daily_candles_date ON historical_daily_candles (trade_date);
