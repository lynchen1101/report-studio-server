package com.reportstudio.service;

import com.reportstudio.model.Dataset;
import com.reportstudio.model.ReportDetail;
import com.reportstudio.model.ReportParam;
import com.reportstudio.model.ReportParamGroup;
import com.reportstudio.model.ReportSqlParam;
import com.reportstudio.model.ReportSummary;
import com.reportstudio.model.ReportTemplate;
import com.reportstudio.repo.DatasetRepository;
import com.reportstudio.repo.ReportRepository;
import com.reportstudio.sql.NamedSql;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

@Service
public class ReportParamSync {
    private static final Set<String> TYPES = Set.of("text", "number", "date", "select", "range");
    private final ReportRepository reports;
    private final DatasetRepository datasets;

    public ReportParamSync(ReportRepository reports, DatasetRepository datasets) {
        this.reports = reports;
        this.datasets = datasets;
    }

    public ReportTemplate mergeInto(ReportTemplate template, long reportId) {
        ReportTemplate next = template == null ? ReportTemplate.createDefault() : template;
        next.setParams(mergedParams(next.getParams(), datasets.listForReport(reportId)));
        return next;
    }

    public void persist(long reportId) {
        ReportDetail detail = reports.findById(reportId).orElse(null);
        if (detail == null || detail.deletedAt() != null || detail.template() == null) {
            return;
        }
        ReportTemplate template = detail.template();
        List<ReportParam> merged = mergedParams(template.getParams(), datasets.listForReport(reportId));
        if (sameParams(template.getParams(), merged)) {
            return;
        }
        template.setParams(merged);
        reports.updateTemplate(reportId, template);
    }

    public void persistForDataset(long datasetId) {
        for (Long reportId : datasets.reportIds(datasetId)) {
            persist(reportId);
        }
    }

    public List<ReportParamGroup> listGroups() {
        List<ReportParamGroup> groups = new ArrayList<>();
        for (ReportSummary report : reports.list()) {
            List<ReportSqlParam> params = describe(report.id());
            if (!params.isEmpty()) {
                groups.add(new ReportParamGroup(report.id(), report.name(), report.kind(), params));
            }
        }
        return groups;
    }

    public ReportSqlParam updateMeta(long reportId, String name, String label, String type, String defaultValue, String options) {
        ReportDetail detail = reports.findById(reportId).orElseThrow(() -> new NoSuchElementException("报表不存在"));
        if (detail.deletedAt() != null) {
            throw new NoSuchElementException("报表不存在");
        }
        String paramName = requireName(name);
        persist(reportId);
        ReportDetail fresh = reports.findById(reportId).orElseThrow(() -> new NoSuchElementException("报表不存在"));
        ReportTemplate template = fresh.template();
        List<ReportParam> params = template.getParams() == null ? new ArrayList<>() : new ArrayList<>(template.getParams());
        ReportParam current = params.stream().filter(item -> paramName.equals(item.getName())).findFirst()
                .orElseThrow(() -> new NoSuchElementException("参数不存在"));
        current.setLabel(cleanLabel(label, paramName));
        current.setType(cleanType(type, paramName));
        current.setDefaultValue(cleanDefault(defaultValue));
        current.setOptions(cleanOptions(options));
        template.setParams(params);
        reports.updateTemplate(reportId, template);
        return describe(reportId).stream().filter(item -> paramName.equals(item.name())).findFirst()
                .orElseThrow(() -> new NoSuchElementException("参数不存在"));
    }

    private List<ReportSqlParam> describe(long reportId) {
        ReportDetail detail = reports.findById(reportId).orElse(null);
        if (detail == null || detail.template() == null) {
            return List.of();
        }
        List<Dataset> reportDatasets = datasets.listForReport(reportId);
        Map<String, ReportParam> defined = index(detail.template().getParams());
        Map<String, LinkedHashSet<String>> sources = sources(reportDatasets);
        List<ReportSqlParam> rows = new ArrayList<>();
        LinkedHashSet<String> names = new LinkedHashSet<>(sources.keySet());
        names.addAll(defined.keySet());
        for (String name : names) {
            ReportParam current = defined.get(name);
            rows.add(new ReportSqlParam(
                    name,
                    current == null || current.getLabel() == null || current.getLabel().isBlank() ? name : current.getLabel(),
                    current == null ? inferType(name) : cleanType(current.getType(), name),
                    current == null || current.getDefaultValue() == null ? "" : current.getDefaultValue(),
                    current == null || current.getOptions() == null ? "" : current.getOptions(),
                    List.copyOf(sources.getOrDefault(name, new LinkedHashSet<>()))
            ));
        }
        return rows;
    }

    private static List<ReportParam> mergedParams(List<ReportParam> defined, List<Dataset> reportDatasets) {
        Map<String, ReportParam> existing = index(defined);
        LinkedHashMap<String, ReportParam> merged = new LinkedHashMap<>();
        for (ReportParam param : existing.values()) {
            merged.put(param.getName(), copy(param));
        }
        for (String name : sources(reportDatasets).keySet()) {
            if (!merged.containsKey(name) && validName(name)) {
                merged.put(name, created(name));
            }
        }
        return new ArrayList<>(merged.values());
    }

    private static Map<String, LinkedHashSet<String>> sources(List<Dataset> reportDatasets) {
        Map<String, LinkedHashSet<String>> sources = new LinkedHashMap<>();
        for (Dataset dataset : reportDatasets) {
            List<String> names = dataset.params() == null || dataset.params().isEmpty()
                    ? NamedSql.uniqueNames(dataset.sql())
                    : dataset.params();
            if (!"sql".equals(dataset.kind()) && (dataset.params() == null || dataset.params().isEmpty())) {
                continue;
            }
            for (String name : names) {
                if (!validName(name)) {
                    continue;
                }
                sources.computeIfAbsent(name, key -> new LinkedHashSet<>()).add(dataset.name());
            }
        }
        return sources;
    }

    private static Map<String, ReportParam> index(List<ReportParam> defined) {
        Map<String, ReportParam> map = new LinkedHashMap<>();
        if (defined == null) {
            return map;
        }
        for (ReportParam param : defined) {
            if (param != null && validName(param.getName())) {
                map.put(param.getName(), param);
            }
        }
        return map;
    }

    private static ReportParam created(String name) {
        ReportParam param = new ReportParam();
        param.setName(name);
        param.setLabel(name);
        param.setType(inferType(name));
        param.setDefaultValue("");
        param.setOptions("");
        return param;
    }

    private static ReportParam copy(ReportParam source) {
        ReportParam param = new ReportParam();
        param.setName(source.getName());
        param.setLabel(source.getLabel() == null || source.getLabel().isBlank() ? source.getName() : source.getLabel());
        param.setType(cleanType(source.getType(), source.getName()));
        param.setDefaultValue(source.getDefaultValue() == null ? "" : source.getDefaultValue());
        param.setOptions(source.getOptions() == null ? "" : source.getOptions());
        return param;
    }

    private static boolean sameParams(List<ReportParam> left, List<ReportParam> right) {
        List<ReportParam> a = left == null ? List.of() : left;
        if (a.size() != right.size()) {
            return false;
        }
        for (int i = 0; i < a.size(); i++) {
            ReportParam one = a.get(i);
            ReportParam two = right.get(i);
            if (one == null || two == null || !java.util.Objects.equals(one.getName(), two.getName())) {
                return false;
            }
        }
        return true;
    }

    private static String inferType(String name) {
        String lower = name.toLowerCase();
        if (lower.equals("start") || lower.equals("end") || lower.endsWith("date") || lower.endsWith("_at")) {
            return "date";
        }
        return "text";
    }

    private static boolean validName(String name) {
        return name != null && name.matches("[A-Za-z_][A-Za-z0-9_]{0,31}");
    }

    private static String requireName(String name) {
        if (!validName(name)) {
            throw new IllegalArgumentException("参数名无效");
        }
        return name;
    }

    private static String cleanLabel(String label, String fallback) {
        String text = label == null ? "" : label.trim();
        if (text.isEmpty()) {
            return fallback;
        }
        return text.length() > 64 ? text.substring(0, 64) : text;
    }

    private static String cleanType(String type, String name) {
        return type != null && TYPES.contains(type) ? type : inferType(name);
    }

    private static String cleanDefault(String value) {
        if (value == null) {
            return "";
        }
        String text = value.trim();
        return text.length() > 128 ? text.substring(0, 128) : text;
    }

    private static String cleanOptions(String value) {
        if (value == null) {
            return "";
        }
        String text = value.trim();
        return text.length() > 500 ? text.substring(0, 500) : text;
    }
}
