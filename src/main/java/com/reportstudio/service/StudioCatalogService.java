package com.reportstudio.service;

import com.reportstudio.crypto.PasswordCipher;
import com.reportstudio.model.Dataset;
import com.reportstudio.model.Datasource;
import com.reportstudio.model.DatasourceView;
import com.reportstudio.query.CsvTable;
import com.reportstudio.query.JdbcDrivers;
import com.reportstudio.query.QueryResult;
import com.reportstudio.query.QueryService;
import com.reportstudio.repo.DatasetRepository;
import com.reportstudio.repo.DatasourceRepository;
import com.reportstudio.security.OutboundPolicy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.NoSuchElementException;

@Service
public class StudioCatalogService {
    public static final String MYSQL_DRIVER = "com.mysql.cj.jdbc.Driver";
    private final DatasourceRepository datasources;
    private final DatasetRepository datasets;
    private final PasswordCipher cipher;
    private final QueryService queryService;
    private final DatasetRunner datasetsRunner;
    private final ReportParamSync paramSync;
    private final OutboundPolicy outboundPolicy;

    public StudioCatalogService(DatasourceRepository datasources,
                                DatasetRepository datasets,
                                PasswordCipher cipher,
                                QueryService queryService,
                                DatasetRunner datasetsRunner,
                                ReportParamSync paramSync,
                                OutboundPolicy outboundPolicy) {
        this.datasources = datasources;
        this.datasets = datasets;
        this.cipher = cipher;
        this.queryService = queryService;
        this.datasetsRunner = datasetsRunner;
        this.paramSync = paramSync;
        this.outboundPolicy = outboundPolicy;
    }

    public List<DatasourceView> listDatasources() {
        return datasources.list().stream().map(DatasourceView::from).toList();
    }

    public DatasourceView createDatasource(String name, String jdbcUrl, String username, String password, String driverClass) {
        String sourceName = requireName(name, 128, "数据源名称不能为空");
        if (datasources.findByName(sourceName).isPresent()) {
            throw new IllegalArgumentException("数据源名称已存在");
        }
        String url = JdbcDrivers.requireUrl(jdbcUrl);
        outboundPolicy.requireJdbcHostAllowed(url);
        String driver = driver(url, driverClass);
        String user = username == null ? "" : username.trim();
        queryService.testConnection(url, user, password == null ? "" : password, driver);
        long id = datasources.insert(sourceName, url, user, cipher.encrypt(password == null ? "" : password), driver);
        return DatasourceView.from(requiredDatasource(id));
    }

    public DatasourceView updateDatasource(long id, String name, String jdbcUrl, String username, String password, String driverClass) {
        Datasource current = requiredDatasource(id);
        String sourceName = name == null ? current.name() : requireName(name, 128, "数据源名称不能为空");
        datasources.findByName(sourceName).filter(found -> found.id() != id).ifPresent(found -> {
            throw new IllegalArgumentException("数据源名称已存在");
        });
        String url = jdbcUrl == null ? current.jdbcUrl() : JdbcDrivers.requireUrl(jdbcUrl);
        if (jdbcUrl != null && !url.equals(current.jdbcUrl())) {
            outboundPolicy.requireJdbcHostAllowed(url);
        }
        String driver = driver(url, driverClass == null ? current.driverClass() : driverClass);
        String user = username == null ? current.username() : username.trim();
        String plain = password == null || password.isBlank() ? cipher.decrypt(current.passwordEnc()) : password;
        queryService.testConnection(url, user, plain, driver);
        datasources.update(id, sourceName, url, user, cipher.encrypt(plain), driver);
        return DatasourceView.from(requiredDatasource(id));
    }

    public void deleteDatasource(long id) {
        requiredDatasource(id);
        if (datasources.countDatasets(id) > 0) {
            throw new IllegalArgumentException("数据源仍被数据集使用");
        }
        datasources.delete(id);
    }

    public void testDatasource(long id) {
        Datasource source = requiredDatasource(id);
        queryService.testConnection(source.jdbcUrl(), source.username(), cipher.decrypt(source.passwordEnc()), source.driverClass());
    }

    public void testDatasource(String jdbcUrl, String username, String password, String driverClass) {
        String url = JdbcDrivers.requireUrl(jdbcUrl);
        outboundPolicy.requireJdbcHostAllowed(url);
        queryService.testConnection(url, username == null ? "" : username.trim(),
                password == null ? "" : password, driver(url, driverClass));
    }

    public List<String> tables(long id) {
        Datasource source = requiredDatasource(id);
        return queryService.tables(source.jdbcUrl(), source.username(), cipher.decrypt(source.passwordEnc()), source.driverClass());
    }

    public List<String> columns(long id, String table) {
        Datasource source = requiredDatasource(id);
        return queryService.columns(source.jdbcUrl(), source.username(), cipher.decrypt(source.passwordEnc()), source.driverClass(), table);
    }

    public List<Dataset> listDatasets() {
        return datasets.list();
    }

    public List<Dataset> listForReport(long reportId) {
        requireReport(reportId);
        return datasets.listForReport(reportId);
    }

    public List<Dataset> listOutsideReport(long reportId) {
        requireReport(reportId);
        return datasets.listOutsideReport(reportId);
    }

    public Dataset attachDataset(long reportId, long datasetId) {
        requireReport(reportId);
        Dataset dataset = requiredDataset(datasetId);
        datasets.link(reportId, datasetId);
        paramSync.persist(reportId);
        return dataset;
    }

    public void detachDataset(long reportId, long datasetId) {
        requireReport(reportId);
        requiredDataset(datasetId);
        if (!datasets.unlink(reportId, datasetId)) {
            throw new IllegalArgumentException("数据集不在当前报表");
        }
        if (datasets.linkCount(datasetId) == 0) {
            datasets.delete(datasetId);
        }
    }

    public void copyDatasets(long reportId, long fromReportId) {
        requireReport(reportId);
        requireReport(fromReportId);
        datasets.copyLinks(fromReportId, reportId);
        paramSync.persist(reportId);
    }

    @Transactional
    public Dataset createDataset(String name, Long datasourceId, String sql, String kind, Long reportId) {
        if (reportId != null) {
            requireReport(reportId);
        }
        String datasetName = datasetName(name);
        if (datasets.findByName(datasetName).isPresent()) {
            throw new IllegalArgumentException(reportId == null ? "数据集名称已存在" : "数据集名称已存在，可添加到当前报表");
        }
        String datasetKind = normalizeKind(kind);
        Long sourceId = sourceFor(datasetKind, datasourceId);
        String body = normalizeBody(datasetKind, sql);
        if ("api".equals(datasetKind)) {
            outboundPolicy.requireHttpUrlAllowed(body);
        }
        long id = datasets.insert(datasetName, sourceId, body, datasetKind);
        if (reportId != null) {
            datasets.link(reportId, id);
            paramSync.persist(reportId);
        }
        return datasets.findById(id).orElseThrow();
    }

    private void requireReport(long reportId) {
        if (!datasets.reportExists(reportId)) {
            throw new IllegalArgumentException("报表不存在");
        }
    }

    public Dataset updateDataset(long id, String name, Long datasourceId, String sql, String kind) {
        Dataset current = requiredDataset(id);
        String datasetName = name == null ? current.name() : datasetName(name);
        datasets.findByName(datasetName).filter(found -> found.id() != id).ifPresent(found -> {
            throw new IllegalArgumentException("数据集名称已存在");
        });
        String datasetKind = kind == null || kind.isBlank() ? current.kind() : normalizeKind(kind);
        Long sourceId = datasourceId == null
                ? (current.datasourceId() <= 0 ? null : current.datasourceId())
                : sourceFor(datasetKind, datasourceId);
        if (!"sql".equals(datasetKind)) {
            sourceId = null;
        }
        String nextSql = sql == null ? current.sql() : normalizeBody(datasetKind, sql);
        if ("api".equals(datasetKind)) {
            outboundPolicy.requireHttpUrlAllowed(nextSql);
        }
        datasets.update(id, datasetName, sourceId, nextSql, datasetKind);
        paramSync.persistForDataset(id);
        return datasets.findById(id).orElseThrow();
    }

    public void deleteDataset(long id) {
        requiredDataset(id);
        datasets.delete(id);
    }

    public QueryResult runDataset(long id) {
        return runDataset(id, java.util.Map.of());
    }

    public QueryResult runDataset(long id, java.util.Map<String, String> params) {
        return datasetsRunner.run(requiredDataset(id), params == null ? java.util.Map.of() : params);
    }

    private Datasource requiredDatasource(long id) {
        return datasources.findById(id).orElseThrow(() -> new NoSuchElementException("数据源不存在"));
    }

    private Dataset requiredDataset(long id) {
        return datasets.findById(id).orElseThrow(() -> new NoSuchElementException("数据集不存在"));
    }

    private static String normalizeSql(String sql) {
        return com.reportstudio.sql.SqlGuard.validate(sql);
    }

    private static String normalizeKind(String kind) {
        if (kind == null || kind.isBlank() || "sql".equals(kind)) {
            return "sql";
        }
        if (!java.util.Set.of("api", "csv", "bean").contains(kind)) {
            throw new IllegalArgumentException("数据集类型无效");
        }
        return kind;
    }

    private Long sourceFor(String kind, Long datasourceId) {
        if (!"sql".equals(kind)) {
            return null;
        }
        if (datasourceId == null || datasourceId <= 0) {
            throw new IllegalArgumentException("请选择数据源");
        }
        requiredDatasource(datasourceId);
        return datasourceId;
    }

    private static String normalizeBody(String kind, String sql) {
        if ("sql".equals(kind)) {
            return normalizeSql(sql);
        }
        if (sql == null || sql.isBlank()) {
            throw new IllegalArgumentException("数据集内容不能为空");
        }
        String trimmed = sql.trim();
        if ("api".equals(kind)) {
            if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
                throw new IllegalArgumentException("接口地址只支持 http 或 https");
            }
            if (trimmed.length() > 1000) {
                throw new IllegalArgumentException("接口地址过长");
            }
            return trimmed;
        }
        if ("csv".equals(kind)) {
            CsvTable.parse(trimmed);
            return trimmed;
        }
        if (!trimmed.matches("[A-Za-z_][A-Za-z0-9_]{0,63}")) {
            throw new IllegalArgumentException("Bean 名称无效");
        }
        return trimmed;
    }

    private static String datasetName(String name) {
        String trimmed = requireName(name, 64, "数据集名称不能为空");
        if (!trimmed.matches("[A-Za-z_][A-Za-z0-9_]{0,63}")) {
            throw new IllegalArgumentException("数据集名称需以字母或下划线开头，只能包含字母、数字和下划线");
        }
        return trimmed;
    }

    private static String driver(String jdbcUrl, String driverClass) {
        return JdbcDrivers.resolve(jdbcUrl == null ? "" : jdbcUrl, driverClass);
    }

    private static String requireName(String name, int max, String emptyMessage) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException(emptyMessage);
        }
        String trimmed = name.trim();
        if (trimmed.length() > max) {
            throw new IllegalArgumentException("名称不能超过 " + max + " 个字符");
        }
        return trimmed;
    }
}
