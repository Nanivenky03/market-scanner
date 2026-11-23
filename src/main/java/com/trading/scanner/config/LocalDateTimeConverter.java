package com.trading.scanner.config;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;

@Converter(autoApply = true)
public class LocalDateTimeConverter implements AttributeConverter<LocalDateTime, String> {

    @Override
    public String convertToDatabaseColumn(LocalDateTime attribute) {
        return attribute != null ? attribute.toString() : null;
    }

    @Override
    public LocalDateTime convertToEntityAttribute(String dbData) {
        if (dbData == null || dbData.isBlank()) {
            return null;
        }

        try {
            return LocalDateTime.parse(dbData);
        } catch (Exception ignored) {
            // intentional: first of two accepted formats; the final throw below reports an unparseable value
        }

        try {
            return OffsetDateTime.parse(dbData.replace(' ', 'T')).toLocalDateTime();
        } catch (Exception ignored) {
            // intentional: second accepted format; the final throw below reports an unparseable value
        }

        throw new IllegalArgumentException("Unable to parse LocalDateTime from db value: " + dbData);
    }
}