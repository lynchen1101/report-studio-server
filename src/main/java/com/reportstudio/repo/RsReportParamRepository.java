package com.reportstudio.repo;

import com.reportstudio.model.RsReportParam;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
public class RsReportParamRepository {
    private final JdbcTemplate jdbc;

    public RsReportParamRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static final RowMapper<RsReportParam> ROW = (rs, rowNum) -> new RsReportParam(
            rs.getLong("id"),
            rs.getString("param_code"),
            rs.getString("param_name"),
            rs.getString("param_value"),
            rs.getString("created_by"),
            rs.getString("updated_by"),
            toInstant(rs.getTimestamp("created_at")),
            toInstant(rs.getTimestamp("updated_at"))
    );

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }

    public List<RsReportParam> list() {
        return jdbc.query("""
                select id, param_code, param_name, param_value, created_by, updated_by, created_at, updated_at
                from rs_report_param
                order by param_code
                """, ROW);
    }

    public Optional<RsReportParam> findById(long id) {
        List<RsReportParam> rows = jdbc.query("""
                select id, param_code, param_name, param_value, created_by, updated_by, created_at, updated_at
                from rs_report_param where id = ?
                """, ROW, id);
        return rows.stream().findFirst();
    }

    public Optional<RsReportParam> findByCode(String code) {
        List<RsReportParam> rows = jdbc.query("""
                select id, param_code, param_name, param_value, created_by, updated_by, created_at, updated_at
                from rs_report_param where param_code = ?
                """, ROW, code);
        return rows.stream().findFirst();
    }

    public RsReportParam insert(String code, String name, String value, String actor) {
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement("""
                    insert into rs_report_param(param_code, param_name, param_value, created_by, updated_by)
                    values (?,?,?,?,?)
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, code);
            ps.setString(2, name);
            ps.setString(3, value);
            ps.setString(4, actor);
            ps.setString(5, actor);
            return ps;
        }, keys);
        Number key = keys.getKey();
        long id = key == null ? 0L : key.longValue();
        return findById(id).orElseThrow();
    }

    public RsReportParam update(long id, String code, String name, String value, String actor) {
        int n = jdbc.update("""
                update rs_report_param
                set param_code = ?, param_name = ?, param_value = ?, updated_by = ?
                where id = ?
                """, code, name, value, actor, id);
        if (n == 0) {
            throw new IllegalArgumentException("参数不存在");
        }
        return findById(id).orElseThrow();
    }

    public void delete(long id) {
        int n = jdbc.update("delete from rs_report_param where id = ?", id);
        if (n == 0) {
            throw new IllegalArgumentException("参数不存在");
        }
    }
}