package fr.spectra.persistence;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import fr.spectra.dto.IngestionTask;
import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

import java.util.List;

@Converter
public class ArchivedDuplicateListConverter implements AttributeConverter<List<IngestionTask.ArchivedDuplicate>, String> {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<List<IngestionTask.ArchivedDuplicate>> TYPE = new TypeReference<>() {};

    @Override
    public String convertToDatabaseColumn(List<IngestionTask.ArchivedDuplicate> attribute) {
        if (attribute == null || attribute.isEmpty()) return "[]";
        try {
            return MAPPER.writeValueAsString(attribute);
        } catch (Exception e) {
            return "[]";
        }
    }

    @Override
    public List<IngestionTask.ArchivedDuplicate> convertToEntityAttribute(String dbData) {
        if (dbData == null || dbData.isBlank()) return List.of();
        try {
            return MAPPER.readValue(dbData, TYPE);
        } catch (Exception e) {
            return List.of();
        }
    }
}
