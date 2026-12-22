package com.reportstudio.repo;

import com.reportstudio.model.StudioUser;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.util.List;
import java.util.Optional;

@Repository
public class UserRepository {
    private final JdbcTemplate jdbc;

    public UserRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<StudioUser> findByUsername(String username) {
        return one("select id, username, password_hash, display_name, enabled from rs_user where username = ?", username);
    }

    public Optional<StudioUser> findById(long id) {
        return one("select id, username, password_hash, display_name, enabled from rs_user where id = ?", id);
    }

    public long insert(String username, String passwordHash, String displayName) {
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    "insert into rs_user(username, password_hash, display_name, enabled) values (?,?,?,?)",
                    new String[]{"id"});
            statement.setString(1, username);
            statement.setString(2, passwordHash);
            statement.setString(3, displayName);
            statement.setBoolean(4, true);
            return statement;
        }, keys);
        return JdbcKeys.id(keys);
    }

    private Optional<StudioUser> one(String sql, Object id) {
        List<StudioUser> rows = jdbc.query(sql, (rs, rowNum) -> new StudioUser(
                rs.getLong("id"),
                rs.getString("username"),
                rs.getString("password_hash"),
                rs.getString("display_name"),
                rs.getBoolean("enabled")), id);
        return rows.stream().findFirst();
    }
}
