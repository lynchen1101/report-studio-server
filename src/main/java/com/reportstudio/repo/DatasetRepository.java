package com.reportstudio.repo;

import com.reportstudio.model.Dataset;
import com.reportstudio.sql.NamedSql;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Types;
import java.util.List;
import java.util.Optional;

@Repository
public class DatasetRepository {
    private static final String SELECT = """
            select d.id, d.name, d.datasource_id, s.name as datasource_name, d.sql_text, d.kind
            from rs_dataset d
            left join rs_datasource s on s.id = d.datasource_id
            """;
    private final JdbcTemplate jdbc;

    public DatasetRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Dataset> list() {
        return jdbc.query(SELECT + " order by d.id desc", (rs, rowNum) -> map(rs));
    }

    public List<Dataset> listForReport(long reportId) {
        return jdbc.query(SELECT + """
                 join rs_report_dataset link on link.dataset_id = d.id
                 where link.report_id = ?
                 order by d.id desc
                """, (rs, rowNum) -> map(rs), reportId);
    }

    public List<Dataset> listOutsideReport(long reportId) {
        return jdbc.query(SELECT + """
                 where d.id not in (select dataset_id from rs_report_dataset where report_id = ?)
                 order by d.name
                """, (rs, rowNum) -> map(rs), reportId);
    }

    public void link(long reportId, long datasetId) {
        jdbc.update("""
                insert into rs_report_dataset(report_id, dataset_id) values (?, ?)
                on conflict (report_id, dataset_id) do nothing
                """, reportId, datasetId);
    }

    public void copyLinks(long fromReportId, long toReportId) {
        jdbc.update("""
                insert into rs_report_dataset(report_id, dataset_id)
                select ?, dataset_id from rs_report_dataset where report_id = ?
                on conflict (report_id, dataset_id) do nothing
                """, toReportId, fromReportId);
    }

    public boolean unlink(long reportId, long datasetId) {
        int removed = jdbc.update("delete from rs_report_dataset where report_id = ? and dataset_id = ?", reportId, datasetId);
        return removed > 0;
    }

    public int linkCount(long datasetId) {
        Integer count = jdbc.queryForObject("select count(*) from rs_report_dataset where dataset_id = ?", Integer.class, datasetId);
        return count == null ? 0 : count;
    }

    public List<Long> reportIds(long datasetId) {
        return jdbc.query("select report_id from rs_report_dataset where dataset_id = ? order by report_id",
                (rs, rowNum) -> rs.getLong("report_id"), datasetId);
    }

    public boolean reportExists(long reportId) {
        Integer count = jdbc.queryForObject("select count(*) from rs_report where id = ?", Integer.class, reportId);
        return count != null && count > 0;
    }

    public Optional<Dataset> findById(long id) {
        return jdbc.query(SELECT + " where d.id = ?", (rs, rowNum) -> map(rs), id).stream().findFirst();
    }

    public Optional<Dataset> findByName(String name) {
        return jdbc.query(SELECT + " where d.name = ?", (rs, rowNum) -> map(rs), name).stream().findFirst();
    }

    public long insert(String name, Long datasourceId, String sql, String kind) {
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(
                    "insert into rs_dataset(name, datasource_id, sql_text, kind) values (?,?,?,?)",
                    new String[]{"id"});
            ps.setString(1, name);
            if (datasourceId == null) {
                ps.setNull(2, Types.BIGINT);
            } else {
                ps.setLong(2, datasourceId);
            }
            ps.setString(3, sql);
            ps.setString(4, kind);
            return ps;
        }, keys);
        return JdbcKeys.id(keys);
    }

    public void update(long id, String name, Long datasourceId, String sql, String kind) {
        jdbc.update("update rs_dataset set name = ?, datasource_id = ?, sql_text = ?, kind = ? where id = ?",
                ps -> {
                    ps.setString(1, name);
                    if (datasourceId == null) {
                        ps.setNull(2, Types.BIGINT);
                    } else {
                        ps.setLong(2, datasourceId);
                    }
                    ps.setString(3, sql);
                    ps.setString(4, kind);
                    ps.setLong(5, id);
                });
    }

    public void delete(long id) {
        jdbc.update("delete from rs_dataset where id = ?", id);
    }

    private static Dataset map(java.sql.ResultSet rs) throws java.sql.SQLException {
        long sourceId = rs.getLong("datasource_id");
        if (rs.wasNull()) {
            sourceId = 0;
        }
        String kind = rs.getString("kind");
        String sql = rs.getString("sql_text");
        String datasetKind = kind == null || kind.isBlank() ? "sql" : kind;
        List<String> params = "sql".equals(datasetKind) ? NamedSql.uniqueNames(sql) : List.of();
        return new Dataset(rs.getLong("id"), rs.getString("name"), sourceId, rs.getString("datasource_name"),
                sql, datasetKind, params);
    }
}
