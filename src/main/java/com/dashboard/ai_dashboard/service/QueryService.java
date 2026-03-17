package com.dashboard.ai_dashboard.service;

import com.dashboard.ai_dashboard.dto.QueryRequest;
import com.dashboard.ai_dashboard.dto.QueryResponse;
import com.dashboard.ai_dashboard.model.Dataset;
import com.dashboard.ai_dashboard.repository.DatasetRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class QueryService {

    private final DatasetRepository datasetRepository;
    private final JdbcTemplate jdbcTemplate;
    private final GeminiService geminiService;

    public QueryResponse processQuery(QueryRequest request){

        Dataset dataset = datasetRepository.findById(request.getDatasetId())
                .orElseThrow(() -> new RuntimeException("Dataset not found"));

        String tableName = dataset.getTableName();
        String columns = dataset.getColumns();

        String prompt = """
            You are a PostgreSQL expert.
            
            Table name: %s
            Columns: %s
            
            Generate a PostgreSQL SQL query for the following question:
            %s
            
            Return ONLY SQL. Do not explain anything. Do not use markdown blocks like ```sql.
            """.formatted(tableName, columns, request.getQuery());

        String sql = geminiService.generateSQL(prompt);

        // Fix numeric aggregations
        sql = sql.replaceAll("SUM\\((.*?)\\)", "SUM(CAST($1 AS NUMERIC))");
        sql = sql.replaceAll("AVG\\((.*?)\\)", "AVG(CAST($1 AS NUMERIC))");

        // SECURITY FIX: Check before executing!
        if(!sql.toLowerCase().trim().startsWith("select")){
            throw new RuntimeException("Only SELECT queries are allowed");
        }

        // Execute safe query
        List<Map<String,Object>> result = jdbcTemplate.queryForList(sql);

        // Detect chart type based on user request and result size
        String chartType = request.getChartType();
        if (chartType == null || chartType.isEmpty()) {
            chartType = detectChartType(request.getQuery(), result);
        }

        List<String> labels = new ArrayList<>();
        List<Object> values = new ArrayList<>();

        // Only build chart labels/values if the type is NOT 'table'
        if (!"table".equalsIgnoreCase(chartType) && !result.isEmpty()) {
            Map<String,Object> firstRow = result.get(0);
            List<String> cols = new ArrayList<>(firstRow.keySet());

            // A chart requires at least 2 columns (e.g., Category and Metric)
            if (cols.size() >= 2) {
                String labelColumn = cols.get(0);
                String valueColumn = cols.get(1);

                for(Map<String,Object> row : result){
                    labels.add(String.valueOf(row.get(labelColumn)));
                    values.add(row.get(valueColumn));
                }
            } else {
                // Fallback: If there's only 1 column, we can't chart it. Force table view.
                chartType = "table";
            }
        }

        return new QueryResponse(
                sql,
                result,
                chartType,
                labels,
                values
        );
    }

    private String detectChartType(String query, List<Map<String,Object>> result){
        query = query.toLowerCase();

        // 1. Explicit text hints for raw data
        if(query.contains("list") || query.contains("show me all") || query.contains("details") || query.contains("table")){
            return "table";
        }

        // 2. Structural hint: If the query returns a lot of columns, it's likely a raw data dump, not a chart
        if (result != null && !result.isEmpty()) {
            int columnCount = result.get(0).keySet().size();
            if (columnCount > 3) {
                return "table";
            }
        }

        // 3. Chart hints
        if(query.contains("trend") || query.contains("over time")){
            return "line";
        }

        if(query.contains("distribution") || query.contains("percentage")){
            return "pie";
        }

        // Default to bar chart if it looks like aggregated data (2-3 columns)
        return "bar";
    }
}