package com.trading.scanner.service.provider.angelone.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

public final class AngelOneMarketDtos {

        private AngelOneMarketDtos() {
        }

        public record AngelOneCandleRequest(
                        String exchange,
                        String symboltoken,
                        String interval,
                        String fromdate,
                        String todate) {
        }

        @JsonIgnoreProperties(ignoreUnknown = true)
        public record AngelOneCandleResponse(
                        Boolean status,
                        String message,
                        String errorcode,
                        List<List<Object>> data) {
        }

        public record AngelOneSearchScripRequest(
                        String exchange,
                        String searchscrip) {
        }

        @JsonIgnoreProperties(ignoreUnknown = true)
        public record AngelOneSearchScripResponse(
                        Boolean status,
                        String message,
                        String errorcode,
                        List<AngelOneSearchScripItem> data) {

                @JsonIgnoreProperties(ignoreUnknown = true)
                public record AngelOneSearchScripItem(
                                String exchange,
                                String tradingsymbol,
                                String symboltoken,
                                @JsonProperty("symbol") String baseSymbol,
                                String name,
                                @JsonProperty("instrumenttype") String instrumentType,
                                @JsonProperty("exch_seg") String exchangeSegment,
                                String expiry,
                                String strike,
                                @JsonProperty("lotsize") String lotSize,
                                @JsonProperty("tick_size") String tickSize) {

                        public AngelOneSearchScripItem(
                                        String exchange,
                                        String tradingsymbol,
                                        String symboltoken) {
                                this(
                                                exchange,
                                                tradingsymbol,
                                                symboltoken,
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                null);
                        }
                }
        }

        public record AngelOneMarketQuoteRequest(
                        String mode,
                        java.util.Map<String, List<String>> exchangeTokens) {
        }

        @JsonIgnoreProperties(ignoreUnknown = true)
        public record AngelOneMarketQuoteResponse(
                        Boolean status,
                        String message,
                        String errorcode,
                        AngelOneMarketQuoteData data) {
        }

        @JsonIgnoreProperties(ignoreUnknown = true)
        public record AngelOneMarketQuoteData(
                        List<AngelOneMarketQuoteItem> fetched,
                        List<Object> unfetched) {
        }

        @JsonIgnoreProperties(ignoreUnknown = true)
        public record AngelOneMarketQuoteItem(
                        String exchange,
                        String tradingSymbol,
                        String symbolToken,
                        Double open,
                        Double high,
                        Double low,
                        Double close,
                        Double ltp,
                        Double avgPrice,
                        Long tradeVolume,
                        Double totalTradedValue,
                        Double totalTradedVolume,
                        AngelOneDepth depth,
                        Double upperCircuit,
                        Double lowerCircuit) {

                /** The shape before the order book was read: callers that do not need depth. */
                public AngelOneMarketQuoteItem(String exchange, String tradingSymbol, String symbolToken, Double open, Double high, Double low, Double close,
                                Double ltp, Double avgPrice, Long tradeVolume, Double totalTradedValue, Double totalTradedVolume) {
                        this(exchange, tradingSymbol, symbolToken, open, high, low, close, ltp, avgPrice, tradeVolume, totalTradedValue, totalTradedVolume, null, null, null);
                }
        }

        /** The five best bids (buy) and asks (sell) of the FULL quote. */
        @JsonIgnoreProperties(ignoreUnknown = true)
        public record AngelOneDepth(List<AngelOneDepthLevel> buy, List<AngelOneDepthLevel> sell) {
        }

        @JsonIgnoreProperties(ignoreUnknown = true)
        public record AngelOneDepthLevel(Double price, Long quantity, Long orders) {
        }

        @JsonIgnoreProperties(ignoreUnknown = true)
        public record AngelOneRmsResponse(
                        Boolean status,
                        String message,
                        String errorcode,
                        AngelOneRmsData data) {
        }

        @JsonIgnoreProperties(ignoreUnknown = true)
        public record AngelOneRmsData(
                        String net,
                        String availablecash,
                        String availablemargin,
                        String collateral,
                        String m2munrealized,
                        String m2mrealized,
                        String utiliseddebits) {

                public Double getAvailableCashAsDouble() {
                        try {
                                if (availablecash != null && !availablecash.isBlank()) {
                                        return Double.parseDouble(availablecash);
                                }
                                if (net != null && !net.isBlank()) {
                                        return Double.parseDouble(net);
                                }
                        } catch (Exception ignored) {
                                // intentional: unreadable cash is treated as 0, so no order can be sized from it
                        }
                        return 0.0;
                }
        }

        @JsonIgnoreProperties(ignoreUnknown = true)
        public record AngelOneTradeBookResponse(
                        Boolean status,
                        String message,
                        String errorcode,
                        List<AngelOneTradeBookItem> data) {
        }

        @JsonIgnoreProperties(ignoreUnknown = true)
        public record AngelOneTradeBookItem(
                        String exchange,
                        @JsonProperty("producttype") String productType,
                        @JsonProperty("tradingsymbol") String tradingSymbol,
                        @JsonProperty("symboltoken") String symbolToken,
                        @JsonProperty("orderid") String orderId,
                        @JsonProperty("tradeid") String tradeId,
                        @JsonProperty("fillprice") String fillPrice,
                        @JsonProperty("fillsize") String fillSize,
                        @JsonProperty("filltime") String fillTime,
                        @JsonProperty("tradevalue") String tradeValue) {

                public Double getFillPriceAsDouble() {
                        try {
                                if (fillPrice != null && !fillPrice.isBlank()) {
                                        return Double.parseDouble(fillPrice);
                                }
                        } catch (Exception ignored) {
                                // intentional: unreadable fill price reads as 0 (these getters have no callers today)
                        }
                        return 0.0;
                }

                public Integer getFillSizeAsInt() {
                        try {
                                if (fillSize != null && !fillSize.isBlank()) {
                                        return Integer.parseInt(fillSize);
                                }
                        } catch (Exception ignored) {
                                // intentional: unreadable fill size reads as 0 (these getters have no callers today)
                        }
                        return 0;
                }
        }
}
