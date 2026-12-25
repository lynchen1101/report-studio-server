package com.reportstudio.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.reportstudio.crypto.PasswordCipher;
import com.reportstudio.model.Dataset;
import com.reportstudio.model.Datasource;
import com.reportstudio.query.CsvTable;
import com.reportstudio.query.QueryResult;
import com.reportstudio.query.QueryService;
import com.reportstudio.query.ReportDatasetBean;
import com.reportstudio.repo.DatasourceRepository;
import com.reportstudio.security.OutboundPolicy;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.context.ApplicationContext;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

@Service
public class DatasetRunner {
    private final QueryService queryService;
    private final DatasourceRepository datasources;
    private final PasswordCipher cipher;
    private final ApplicationContext context;
    private final ObjectMapper mapper;
    private final OutboundPolicy outboundPolicy;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    public DatasetRunner(QueryService queryService,
                         DatasourceRepository datasources,
                         PasswordCipher cipher,
                         ApplicationContext context,
                         ObjectMapper mapper,
                         OutboundPolicy outboundPolicy) {
        this.queryService = queryService;
        this.datasources = datasources;
        this.cipher = cipher;
        this.context = context;
        this.mapper = mapper;
        this.outboundPolicy = outboundPolicy;
    }

    public QueryResult run(Dataset dataset, Map<String, String> params) {
        String kind = dataset.kind() == null || dataset.kind().isBlank() ? "sql" : dataset.kind();
        return switch (kind) {
            case "api" -> api(dataset.sql(), params);
            case "csv" -> CsvTable.parse(dataset.sql());
            case "bean" -> bean(dataset.sql(), params);
            default -> query(dataset, dataset.sql(), params);
        };
    }

    public QueryResult query(Dataset dataset, String sql, Map<String, String> params) {
        if (dataset.datasourceId() <= 0) {
            return queryService.queryLocal(dataset.sql(), params);
        }
        Datasource source = datasources.findById(dataset.datasourceId())
                .orElseThrow(() -> new IllegalArgumentException("数据源不存在：" + dataset.datasourceName()));
        return queryService.query(source.jdbcUrl(), source.username(), cipher.decrypt(source.passwordEnc()),
                source.driverClass(), sql, params);
    }

    private QueryResult api(String rawUrl, Map<String, String> params) {
        String url = applyParams(rawUrl, params);
        outboundPolicy.requireHttpUrlAllowed(url);
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(8))
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalArgumentException("接口返回 " + response.statusCode());
            }
            if (response.body().length > 1_000_000) {
                throw new IllegalArgumentException("接口返回超过 1MB");
            }
            return jsonRows(mapper.readTree(response.body()));
        } catch (IllegalArgumentException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalArgumentException("接口请求失败：" + ex.getMessage());
        }
    }

    private QueryResult bean(String name, Map<String, String> params) {
        if (name == null || !name.matches("[A-Za-z_][A-Za-z0-9_]{0,63}")) {
            throw new IllegalArgumentException("Bean 名称无效");
        }
        try {
            Object found = context.getBean(name.trim());
            if (!(found instanceof ReportDatasetBean datasetBean)) {
                throw new IllegalArgumentException("找不到数据集 Bean：" + name);
            }
            List<Map<String, Object>> loaded = datasetBean.load(params == null ? Map.of() : params);
            if (loaded == null) {
                loaded = List.of();
            }
            boolean truncated = loaded.size() > 2000;
            List<Map<String, Object>> rows = loaded.size() > 2000 ? loaded.subList(0, 2000) : loaded;
            LinkedHashSet<String> columns = new LinkedHashSet<>();
            for (Map<String, Object> row : rows) {
                if (row != null) {
                    columns.addAll(row.keySet());
                }
            }
            return new QueryResult(new ArrayList<>(columns), rows, truncated);
        } catch (NoSuchBeanDefinitionException ex) {
            throw new IllegalArgumentException("找不到数据集 Bean：" + name);
        }
    }

    private static String applyParams(String rawUrl, Map<String, String> params) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException("接口地址不能为空");
        }
        String url = rawUrl.trim();
        if (params != null) {
            List<String> names = new ArrayList<>(params.keySet());
            names.sort(Comparator.comparingInt(String::length).reversed());
            for (String name : names) {
                String value = params.get(name) == null ? "" : params.get(name);
                String encoded = URLEncoder.encode(value, StandardCharsets.UTF_8);
                url = url.replace("{" + name + "}", encoded);
                url = url.replace(":" + name, encoded);
            }
        }
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            throw new IllegalArgumentException("接口地址只支持 http 或 https");
        }
        return url;
    }

    private static QueryResult jsonRows(JsonNode root) {
        JsonNode array = root;
        if (root != null && root.isObject()) {
            if (root.path("data").isArray()) {
                array = root.path("data");
            } else if (root.path("records").isArray()) {
                array = root.path("records");
            } else if (root.path("rows").isArray()) {
                array = root.path("rows");
            } else {
                array = null;
            }
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        LinkedHashSet<String> columns = new LinkedHashSet<>();
        if (array != null && array.isArray()) {
            for (JsonNode node : array) {
                if (!node.isObject() || rows.size() >= 2000) {
                    continue;
                }
                Map<String, Object> row = new LinkedHashMap<>();
                node.fields().forEachRemaining(entry -> {
                    columns.add(entry.getKey());
                    row.put(entry.getKey(), entry.getValue().isNull() ? "" : entry.getValue().isValueNode()
                            ? entry.getValue().asText() : entry.getValue().toString());
                });
                rows.add(row);
            }
            return new QueryResult(new ArrayList<>(columns), rows, array.size() > 2000);
        }
        if (root != null && root.isObject()) {
            Map<String, Object> row = new LinkedHashMap<>();
            root.fields().forEachRemaining(entry -> {
                columns.add(entry.getKey());
                row.put(entry.getKey(), entry.getValue().isValueNode() ? entry.getValue().asText() : entry.getValue().toString());
            });
            rows.add(row);
        }
        return new QueryResult(new ArrayList<>(columns), rows, false);
    }
}
