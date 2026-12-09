package com.reportstudio.repo;

import com.reportstudio.model.Datasource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;
import java.util.Optional;

@Repository
public class DatasourceRepository {
    private final JdbcTemplate jdbc;

    public DatasourceRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Datasource> list() {
        return jdbc.query("select id, name, jdbc_url, username, password_enc, driver_class from rs_datasource order by id desc",
                (rs, rowNum) -> map(rs.getLong("id"), rs.getString("name"), rs.getString("jdbc_url"),
                        rs.getString("username"), rs.getString("password_enc"), rs.getString("driver_class")));
    }

    public Optional<Datasource> findById(long id) {
        List<Datasource> rows = jdbc.query("select id, name, jdbc_url, username, password_enc, driver_class from rs_datasource where id = ?",
                (rs, rowNum) -> map(rs.getLong("id"), rs.getString("name"), rs.getString("jdbc_url"),
                        rs.getString("username"), rs.getString("password_enc"), rs.getString("driver_class")),
                id);
        return rows.stream().findFirst();
    }

    public Optional<Datasource> findByName(String name) {
        List<Datasource> rows = jdbc.query("select id, name, jdbc_url, username, password_enc, driver_class from rs_datasource where name = ?",
                (rs, rowNum) -> map(rs.getLong("id"), rs.getString("name"), rs.getString("jdbc_url"),
                        rs.getString("username"), rs.getString("password_enc"), rs.getString("driver_class")),
                name);
        return rows.stream().findFirst();
    }

    public long insert(String name, String jdbcUrl, String username, String passwordEnc, String driverClass) {
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(
                    "insert into rs_datasource(name, jdbc_url, username, password_enc, driver_class) values (?,?,?,?,?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, name);
            ps.setString(2, jdbcUrl);
            ps.setString(3, username);
            ps.setString(4, passwordEnc);
            ps.setString(5, driverClass);
            return ps;
        }, keys);
        return JdbcKeys.id(keys);
    }

    public void update(long id, String name, String jdbcUrl, String username, String passwordEnc, String driverClass) {
        jdbc.update("update rs_datasource set name = ?, jdbc_url = ?, username = ?, password_enc = ?, driver_class = ? where id = ?",
                name, jdbcUrl, username, passwordEnc, driverClass, id);
    }

    public int countDatasets(long id) {
        Integer count = jdbc.queryForObject("select count(*) from rs_dataset where datasource_id = ?", Integer.class, id);
        return count == null ? 0 : count;
    }

    public void delete(long id) {
        jdbc.update("delete from rs_datasource where id = ?", id);
    }

    private static Datasource map(long id, String name, String jdbcUrl, String username, String passwordEnc, String driverClass) {
        return new Datasource(id, name, jdbcUrl, username, passwordEnc, driverClass);
    }
}
