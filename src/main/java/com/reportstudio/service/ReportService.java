package com.reportstudio.service;

import com.reportstudio.export.ExcelExporter;
import com.reportstudio.export.PdfExporter;
import com.reportstudio.model.Category;
import com.reportstudio.model.CellBinding;
import com.reportstudio.model.CellData;
import com.reportstudio.model.ChartView;
import com.reportstudio.model.Dataset;
import com.reportstudio.model.PreviewResult;
import com.reportstudio.model.ReportChart;
import com.reportstudio.model.ReportDetail;
import com.reportstudio.model.ReportLink;
import com.reportstudio.model.ReportParam;
import com.reportstudio.model.ReportPivot;
import com.reportstudio.model.ReportSummary;
import com.reportstudio.model.ReportTemplate;
import com.reportstudio.query.QueryResult;
import com.reportstudio.repo.DatasetRepository;
import com.reportstudio.repo.ReportRepository;
import com.reportstudio.template.CellFormula;
import com.reportstudio.template.TemplateExpander;
import com.reportstudio.template.TemplateValidator;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

@Service
public class ReportService {
    private final ReportRepository reports;
    private final DatasetRepository datasets;
    private final DatasetRunner datasetRunner;
    private final TemplateExpander expander;
    private final ExcelExporter exporter;
    private final PdfExporter pdfExporter;
    private final ReportParamSync paramSync;

    public ReportService(ReportRepository reports,
                         DatasetRepository datasets,
                         DatasetRunner datasetRunner,
                         TemplateExpander expander,
                         ExcelExporter exporter,
                         PdfExporter pdfExporter,
                         ReportParamSync paramSync) {
        this.reports = reports;
        this.datasets = datasets;
        this.datasetRunner = datasetRunner;
        this.expander = expander;
        this.exporter = exporter;
        this.pdfExporter = pdfExporter;
        this.paramSync = paramSync;
    }

    public List<ReportSummary> list() {
        return reports.list();
    }

    public List<String> periods(long id) {
        get(id);
        Dataset dataset = datasets.listForReport(id).stream()
                .filter(item -> item.sql() != null && item.sql().contains("planning_period_code"))
                .findFirst()
                .orElse(null);
        if (dataset == null) {
            return List.of();
        }
        QueryResult result = datasetRunner.query(dataset, """
                select distinct planning_period_code as code
                from themetis_data.project_planning_summary_data
                where workbench_code = 'PROJECT_PLANNING'
                  and planning_period_code is not null
                order by planning_period_code desc
                limit 100
                """, Map.of());
        List<String> codes = new ArrayList<>();
        for (Map<String, Object> row : result.rows()) {
            Object value = row.get("code");
            if (value == null) {
                value = row.get("planning_period_code");
            }
            if (value != null && !String.valueOf(value).isBlank()) {
                codes.add(String.valueOf(value));
            }
        }
        return codes;
    }

    public ReportDetail get(long id) {
        ReportDetail detail = reports.findById(id).orElseThrow(() -> new NoSuchElementException("报表不存在"));
        if (detail.deletedAt() != null) {
            throw new NoSuchElementException("报表不存在");
        }
        ReportTemplate template = paramSync.mergeInto(detail.template(), id);
        return new ReportDetail(detail.id(), detail.name(), detail.description(), template, detail.updatedAt(),
                detail.categoryId(), detail.deletedAt(), detail.kind(), detail.entryPath());
    }

    public List<ReportSummary> listDeleted() {
        return reports.listDeleted();
    }

    public void restore(long id) {
        if (reports.findById(id).isEmpty()) {
            throw new NoSuchElementException("报表不存在");
        }
        reports.restore(id);
    }

    @Transactional
    public void purge(long id) {
        if (reports.findById(id).isEmpty()) {
            throw new NoSuchElementException("报表不存在");
        }
        deleteReportDatasets(id);
        reports.purge(id);
    }

    public void move(List<Long> ids, Long categoryId) {
        if (categoryId != null && reports.listCategories().stream().noneMatch(category -> category.id() == categoryId)) {
            throw new IllegalArgumentException("分类不存在");
        }
        reports.move(ids, categoryId);
    }

    public List<Category> listCategories() {
        return reports.listCategories();
    }

    public Category createCategory(String name, Long parentId) {
        String categoryName = requireName(name, 64);
        List<Category> categories = reports.listCategories();
        if (parentId != null && categories.stream().noneMatch(category -> category.id() == parentId)) {
            throw new IllegalArgumentException("上级文件夹不存在");
        }
        boolean duplicate = categories.stream().anyMatch(category -> category.name().equals(categoryName)
                && java.util.Objects.equals(category.parentId(), parentId));
        if (duplicate) {
            throw new IllegalArgumentException("同级文件夹名称已存在");
        }
        long id = reports.insertCategory(categoryName, parentId);
        return reports.listCategories().stream().filter(category -> category.id() == id).findFirst().orElseThrow();
    }

    public Category renameCategory(long id, String name) {
        String categoryName = requireName(name, 64);
        List<Category> categories = reports.listCategories();
        Category current = categories.stream().filter(category -> category.id() == id).findFirst()
                .orElseThrow(() -> new NoSuchElementException("文件夹不存在"));
        boolean duplicate = categories.stream().anyMatch(category -> category.id() != id
                && category.name().equals(categoryName)
                && java.util.Objects.equals(category.parentId(), current.parentId()));
        if (duplicate) {
            throw new IllegalArgumentException("同级文件夹名称已存在");
        }
        reports.renameCategory(id, categoryName);
        return reports.listCategories().stream().filter(category -> category.id() == id).findFirst().orElseThrow();
    }

    public void deleteCategory(long id) {
        if (reports.listCategories().stream().noneMatch(category -> category.id() == id)) {
            throw new NoSuchElementException("分类不存在");
        }
        reports.deleteCategory(id);
    }

    public ReportDetail create(String name, String description, Long categoryId, String kind, String entryPath) {
        String reportName = name == null || name.isBlank() ? "未命名报表" : requireName(name, 128);
        if (categoryId != null && reports.listCategories().stream().noneMatch(category -> category.id() == categoryId)) {
            throw new IllegalArgumentException("文件夹不存在");
        }
        String reportKind = "board".equals(kind) ? "board" : "sheet";
        ReportTemplate template = ReportTemplate.createDefault();
        long id = reports.insert(reportName, clean(description), template, categoryId, reportKind, boardPath(reportKind, entryPath));
        return get(id);
    }

    public ReportDetail update(long id, String name, String description, ReportTemplate template, String kind, String entryPath) {
        ReportDetail current = get(id);
        String reportName = name == null ? current.name() : requireName(name, 128);
        String reportDescription = description == null ? current.description() : clean(description);
        ReportTemplate next = template == null ? current.template() : template;
        TemplateValidator.validate(next);
        boolean keepKind = kind == null || kind.isBlank();
        String reportKind = keepKind ? ("board".equals(current.kind()) ? "board" : "sheet") : ("board".equals(kind) ? "board" : "sheet");
        String path = null;
        if ("board".equals(reportKind)) {
            path = keepKind && entryPath == null ? current.entryPath() : boardPath(reportKind, entryPath == null ? current.entryPath() : entryPath);
        }
        reports.update(id, reportName, reportDescription, next, reportKind, path);
        return get(id);
    }

    @Transactional
    public void delete(long id) {
        get(id);
        deleteReportDatasets(id);
        reports.delete(id);
    }

    private void deleteReportDatasets(long reportId) {
        for (Dataset dataset : datasets.listForReport(reportId)) {
            datasets.unlink(reportId, dataset.id());
            if (datasets.linkCount(dataset.id()) == 0) {
                datasets.delete(dataset.id());
            }
        }
    }

    public PreviewResult preview(long id, Map<String, String> params) {
        Prepared prepared = prepare(get(id), params);
        return new PreviewResult(prepared.template(), prepared.charts());
    }

    public ExportFile export(long id, Map<String, String> params) {
        ReportDetail report = get(id);
        Prepared prepared = prepare(report, params);
        byte[] bytes = exporter.export(report.name(), prepared.template(), prepared.charts());
        return new ExportFile(safeFile(report.name()) + ".xlsx", bytes);
    }

    public ExportFile pdf(long id, Map<String, String> params) {
        ReportDetail report = get(id);
        Prepared prepared = prepare(report, params);
        byte[] bytes = pdfExporter.export(report.name(), prepared.template(), prepared.charts());
        return new ExportFile(safeFile(report.name()) + ".pdf", bytes);
    }

    private Prepared prepare(ReportDetail report, Map<String, String> incoming) {
        ReportTemplate template = report.template();
        TemplateValidator.validate(template);
        Map<String, String> values = resolveParams(template.getParams(), incoming);
        Set<String> names = new LinkedHashSet<>();
        if (template.getCells() != null) {
            for (CellData cell : template.getCells().values()) {
                CellBinding binding = cell.getBinding();
                if (binding != null && binding.getDataset() != null && !binding.getDataset().isBlank()) {
                    names.add(binding.getDataset());
                }
                names.addAll(CellFormula.datasets(cell.getText()));
            }
        }
        if (template.getCharts() != null) {
            for (ReportChart chart : template.getCharts()) {
                if (chart.getDataset() != null && !chart.getDataset().isBlank()) {
                    names.add(chart.getDataset());
                }
            }
        }
        ReportPivot pivot = template.getPivot();
        if (pivot != null && pivot.getDataset() != null && !pivot.getDataset().isBlank()) {
            names.add(pivot.getDataset());
        }
        ReportLink link = template.getLink();
        if (link != null) {
            if (link.getMasterDataset() != null) {
                names.add(link.getMasterDataset());
            }
            if (link.getDetailDataset() != null) {
                names.add(link.getDetailDataset());
            }
        }
        Map<String, List<Map<String, Object>>> data = new HashMap<>();
        for (String name : names) {
            Dataset dataset = datasets.findByName(name).orElseThrow(() -> new IllegalArgumentException("数据集不存在：" + name));
            data.put(name, datasetRunner.run(dataset, values).rows());
        }
        List<ChartView> charts = new ArrayList<>();
        if (template.getCharts() != null) {
            for (ReportChart chart : template.getCharts()) {
                charts.add(ChartView.from(chart, data.getOrDefault(chart.getDataset(), List.of())));
            }
        }
        return new Prepared(expander.expand(template, data), charts);
    }

    private static Map<String, String> resolveParams(List<ReportParam> defined, Map<String, String> incoming) {
        Map<String, String> values = new LinkedHashMap<>();
        if (defined != null) {
            for (ReportParam param : defined) {
                String value = incoming == null ? null : incoming.get(param.getName());
                if (value == null || value.isBlank()) {
                    value = param.getDefaultValue();
                }
                values.put(param.getName(), value == null ? "" : value);
            }
        }
        if (incoming != null) {
            for (Map.Entry<String, String> entry : incoming.entrySet()) {
                values.putIfAbsent(entry.getKey(), entry.getValue() == null ? "" : entry.getValue());
            }
        }
        return values;
    }

    private record Prepared(ReportTemplate template, List<ChartView> charts) {
    }

    private static String requireName(String name, int max) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("名称不能为空");
        }
        String trimmed = name.trim();
        if (trimmed.length() > max) {
            throw new IllegalArgumentException("名称不能超过 " + max + " 个字符");
        }
        return trimmed;
    }

    private static String safeFile(String name) {
        String cleaned = name == null ? "" : name.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        return cleaned.isEmpty() ? "report" : cleaned;
    }

    private static String boardPath(String kind, String entryPath) {
        if (!"board".equals(kind) || entryPath == null || entryPath.isBlank()) {
            return null;
        }
        String path = entryPath.trim();
        if (path.length() > 256 || !path.startsWith("/") || path.contains("..") || path.contains("://")) {
            throw new IllegalArgumentException("看板地址不合法");
        }
        return path;
    }

    private static String clean(String description) {
        if (description == null || description.isBlank()) {
            return null;
        }
        String trimmed = description.trim();
        if (trimmed.length() > 512) {
            throw new IllegalArgumentException("说明不能超过 512 个字符");
        }
        return trimmed;
    }

    public record ExportFile(String filename, byte[] bytes) {
        public String encodedFilename() {
            return URLEncoder.encode(filename, StandardCharsets.UTF_8).replace("+", "%20");
        }
    }
}
