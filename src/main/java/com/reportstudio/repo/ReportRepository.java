package com.reportstudio.repo;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.reportstudio.model.Category;
import com.reportstudio.model.ReportDetail;
import com.reportstudio.model.ReportSummary;
import com.reportstudio.model.ReportTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;

@Repository
public class ReportRepository {
    private static final DateTimeFormatter FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public ReportRepository(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    public List<ReportSummary> list() {
        return jdbc.query("""
                select id, name, description, updated_at, category_id, deleted_at, kind, entry_path
                from rs_report where deleted_at is null
                order by updated_at desc, id desc
                """, (rs, rowNum) -> summary(rs));
    }

    public List<ReportSummary> listDeleted() {
        return jdbc.query("""
                select id, name, description, updated_at, category_id, deleted_at, kind, entry_path
                from rs_report where deleted_at is not null
                order by deleted_at desc, id desc
                """, (rs, rowNum) -> summary(rs));
    }

    public Optional<ReportDetail> findById(long id) {
        List<ReportDetail> rows = jdbc.query("""
                select id, name, description, template_json, updated_at, category_id, deleted_at, kind, entry_path
                from rs_report where id = ?
                """, (rs, rowNum) -> new ReportDetail(
                rs.getLong("id"),
                rs.getString("name"),
                rs.getString("description"),
                readTemplate(rs.getString("template_json")),
                format(rs.getTimestamp("updated_at")),
                categoryId(rs),
                deletedAt(rs),
                kindOf(rs),
                rs.getString("entry_path")), id);
        return rows.stream().findFirst();
    }

    public long insert(String name, String description, ReportTemplate template, Long categoryId, String kind, String entryPath) {
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        String json = writeTemplate(template);
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(
                    "insert into rs_report(name, description, template_json, category_id, kind, entry_path) values (?,?,?,?,?,?)",
                    new String[]{"id"});
            ps.setString(1, name);
            ps.setString(2, description);
            ps.setString(3, json);
            if (categoryId == null) {
                ps.setNull(4, Types.BIGINT);
            } else {
                ps.setLong(4, categoryId);
            }
            ps.setString(5, kind);
            if (entryPath == null) {
                ps.setNull(6, Types.VARCHAR);
            } else {
                ps.setString(6, entryPath);
            }
            return ps;
        }, keys);
        return JdbcKeys.id(keys);
    }

    public void update(long id, String name, String description, ReportTemplate template, String kind, String entryPath) {
        jdbc.update("update rs_report set name = ?, description = ?, template_json = ?, kind = ?, entry_path = ? where id = ? and deleted_at is null",
                ps -> {
                    ps.setString(1, name);
                    ps.setString(2, description);
                    ps.setString(3, writeTemplate(template));
                    ps.setString(4, kind);
                    if (entryPath == null) {
                        ps.setNull(5, Types.VARCHAR);
                    } else {
                        ps.setString(5, entryPath);
                    }
                    ps.setLong(6, id);
                });
    }

    public void updateTemplate(long id, ReportTemplate template) {
        jdbc.update("update rs_report set template_json = ?, updated_at = current_timestamp where id = ? and deleted_at is null",
                writeTemplate(template), id);
    }

    public void delete(long id) {
        jdbc.update("update rs_report set deleted_at = current_timestamp where id = ? and deleted_at is null", id);
    }

    public void restore(long id) {
        jdbc.update("update rs_report set deleted_at = null where id = ?", id);
    }

    public void purge(long id) {
        jdbc.update("delete from rs_report where id = ?", id);
    }

    public void move(List<Long> ids, Long categoryId) {
        if (ids == null) {
            return;
        }
        for (Long id : ids) {
            if (id == null) {
                continue;
            }
            jdbc.update("update rs_report set category_id = ? where id = ? and deleted_at is null",
                    ps -> {
                        if (categoryId == null) {
                            ps.setNull(1, Types.BIGINT);
                        } else {
                            ps.setLong(1, categoryId);
                        }
                        ps.setLong(2, id);
                    });
        }
    }

    public List<Category> listCategories() {
        return jdbc.query("select id, name, sort_no, parent_id from rs_category order by sort_no, id",
                (rs, rowNum) -> new Category(rs.getLong("id"), rs.getString("name"), rs.getInt("sort_no"), nullableLong(rs, "parent_id")));
    }

    public void renameCategory(long id, String name) {
        jdbc.update("update rs_category set name = ? where id = ?", name, id);
    }

    public long insertCategory(String name, Long parentId) {
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(
                    "insert into rs_category(name, parent_id) values (?,?)", new String[]{"id"});
            ps.setString(1, name);
            if (parentId == null) {
                ps.setNull(2, Types.BIGINT);
            } else {
                ps.setLong(2, parentId);
            }
            return ps;
        }, keys);
        return JdbcKeys.id(keys);
    }

    public void deleteCategory(long id) {
        Long parentId = jdbc.query("select parent_id from rs_category where id = ?",
                rs -> rs.next() ? nullableLong(rs, "parent_id") : null, id);
        jdbc.update("update rs_category set parent_id = ? where parent_id = ?",
                ps -> {
                    if (parentId == null) {
                        ps.setNull(1, Types.BIGINT);
                    } else {
                        ps.setLong(1, parentId);
                    }
                    ps.setLong(2, id);
                });
        jdbc.update("update rs_report set category_id = null where category_id = ?", id);
        jdbc.update("delete from rs_category where id = ?", id);
    }

    private static ReportSummary summary(ResultSet rs) throws SQLException {
        return new ReportSummary(rs.getLong("id"), rs.getString("name"), rs.getString("description"),
                format(rs.getTimestamp("updated_at")), categoryId(rs), deletedAt(rs), kindOf(rs), rs.getString("entry_path"));
    }

    private static String kindOf(ResultSet rs) throws SQLException {
        return "board".equals(rs.getString("kind")) ? "board" : "sheet";
    }

    private static Long categoryId(ResultSet rs) throws SQLException {
        return nullableLong(rs, "category_id");
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private static String deletedAt(ResultSet rs) throws SQLException {
        Timestamp timestamp = rs.getTimestamp("deleted_at");
        return timestamp == null ? null : format(timestamp);
    }

    private ReportTemplate readTemplate(String json) {
        try {
            return mapper.readValue(json, ReportTemplate.class);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("报表模板损坏");
        }
    }

    private String writeTemplate(ReportTemplate template) {
        try {
            return mapper.writeValueAsString(template);
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("模板无法保存");
        }
    }

    private static String format(Timestamp timestamp) {
        if (timestamp == null) {
            return "";
        }
        return timestamp.toLocalDateTime().format(FORMAT);
    }
}
