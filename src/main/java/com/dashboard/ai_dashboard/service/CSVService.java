package com.dashboard.ai_dashboard.service;

import com.dashboard.ai_dashboard.model.Dataset;
import com.dashboard.ai_dashboard.repository.DatasetRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.csv.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class CSVService {

    private final JdbcTemplate jdbcTemplate;
    private final DatasetRepository datasetRepository;

    private static final Pattern NUMERIC = Pattern.compile("^-?\\d+(\\.\\d+)?$");

    public Dataset uploadCSV(MultipartFile file) {
        try {
            // UTF-8 BOM aware reader
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(file.getInputStream(), StandardCharsets.UTF_8));

            CSVParser parser = CSVFormat.DEFAULT
                    .builder()
                    .setIgnoreEmptyLines(true)
                    .setTrim(true)
                    .build()
                    .parse(reader);

            Iterator<CSVRecord> iterator = parser.iterator();

            // Smart header detection — skips BOM rows, junk rows, blank rows
            // Finds first row where first cell is non-empty and non-numeric
            CSVRecord headerRow = null;
            while (iterator.hasNext()) {
                CSVRecord row = iterator.next();
                if (row.size() == 0) continue;

                // Strip BOM and whitespace from first cell
                String first = row.get(0)
                        .replace("\uFEFF", "")  // BOM
                        .replace("\t", "")       // tab
                        .trim();

                // Skip blank or numeric first cells — those are junk/data rows
                if (first.isEmpty()) continue;
                if (NUMERIC.matcher(first).matches()) continue;

                // This is the real header row
                headerRow = row;
                break;
            }

            if (headerRow == null)
                throw new RuntimeException("No valid header row found in CSV");

            // Build and sanitise column names
            List<String> headers = buildHeaders(headerRow);
            log.info("Detected {} columns: {}", headers.size(), headers);

            String tableName = "dataset_" + System.currentTimeMillis();

            createTable(headers, tableName);
            insertRows(iterator, headers, tableName);

            // Save dataset metadata
            Dataset dataset = new Dataset();
            dataset.setName(file.getOriginalFilename());
            dataset.setTableName(tableName);
            dataset.setColumns(String.join(",", headers));
            dataset.setCreatedAt(LocalDateTime.now());

            Dataset saved = datasetRepository.save(dataset);
            log.info("Dataset saved: table={}", tableName);
            return saved;

        } catch (Exception e) {
            log.error("CSV upload failed: {}", e.getMessage());
            throw new RuntimeException("CSV upload failed: " + e.getMessage(), e);
        }
    }

    // Build clean deduplicated column names
    private List<String> buildHeaders(CSVRecord headerRow) {
        List<String> raw = new ArrayList<>();

        for (String h : headerRow) {
            String clean = h
                    .replace("\uFEFF", "")          // remove BOM
                    .trim()
                    .toLowerCase()
                    .replaceAll("[^a-z0-9_]", "_")  // replace special chars
                    .replaceAll("_+", "_")           // collapse underscores
                    .replaceAll("^_|_$", "");        // trim leading/trailing _

            // PostgreSQL column names cannot start with a digit
            if (!clean.isEmpty() && Character.isDigit(clean.charAt(0))) {
                clean = "col_" + clean;
            }

            raw.add(clean.isEmpty() ? "col" : clean);
        }

        // Deduplicate — col, col_2, col_3 etc
        Map<String, Integer> seen = new LinkedHashMap<>();
        for (int i = 0; i < raw.size(); i++) {
            String name = raw.get(i);
            if (seen.containsKey(name)) {
                int count = seen.get(name) + 1;
                seen.put(name, count);
                raw.set(i, name + "_" + count);
            } else {
                seen.put(name, 1);
            }
        }

        return raw;
    }

    // Create table with quoted column names — handles any column name safely
    private void createTable(List<String> headers, String tableName) {
        StringBuilder sql = new StringBuilder("CREATE TABLE ");
        sql.append(tableName).append(" (");

        for (int i = 0; i < headers.size(); i++) {
            sql.append("\"").append(headers.get(i)).append("\" TEXT");
            if (i < headers.size() - 1) sql.append(", ");
        }

        sql.append(")");

        log.info("Creating table: {}", sql);
        jdbcTemplate.execute(sql.toString());
    }

    // Batch insert — much faster than row-by-row
    private void insertRows(Iterator<CSVRecord> iterator, List<String> headers, String tableName) {
        // Build SQL once
        String colList = headers.stream()
                .map(h -> "\"" + h + "\"")
                .collect(Collectors.joining(", "));

        String placeholders = headers.stream()
                .map(h -> "?")
                .collect(Collectors.joining(", "));

        String sql = "INSERT INTO " + tableName +
                " (" + colList + ") VALUES (" + placeholders + ")";

        // Collect rows into batches of 500
        List<Object[]> batch = new ArrayList<>();
        int totalInserted = 0;

        while (iterator.hasNext()) {
            CSVRecord record = iterator.next();

            // Skip blank rows
            if (record.size() == 0) continue;
            if (record.size() == 1 && record.get(0).isBlank()) continue;

            Object[] values = new Object[headers.size()];
            for (int i = 0; i < headers.size(); i++) {
                String val = i < record.size() ? record.get(i) : null;
                // Store empty strings as NULL
                values[i] = (val != null && !val.isBlank()) ? val.trim() : null;
            }

            batch.add(values);

            if (batch.size() == 500) {
                jdbcTemplate.batchUpdate(sql, batch);
                totalInserted += batch.size();
                batch.clear();
                log.info("Inserted {} rows so far...", totalInserted);
            }
        }

        // Insert remaining rows
        if (!batch.isEmpty()) {
            jdbcTemplate.batchUpdate(sql, batch);
            totalInserted += batch.size();
        }

        log.info("Total rows inserted: {}", totalInserted);
    }

    // Get column names for a table — used by query service
    public List<String> getColumns(String tableName) {
        return jdbcTemplate.queryForList(
                "SELECT column_name FROM information_schema.columns " +
                        "WHERE table_schema = 'public' AND table_name = ? " +
                        "ORDER BY ordinal_position",
                String.class,
                tableName
        );
    }
}