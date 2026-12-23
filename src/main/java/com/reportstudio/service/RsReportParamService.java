package com.reportstudio.service;

import com.reportstudio.model.RsReportParam;
import com.reportstudio.repo.RsReportParamRepository;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class RsReportParamService {
    private final RsReportParamRepository params;
    private final AuthService auth;

    public RsReportParamService(RsReportParamRepository params, AuthService auth) {
        this.params = params;
        this.auth = auth;
    }

    public List<RsReportParam> list() {
        return params.list();
    }

    public RsReportParam create(String code, String name, String value) {
        String c = normalizeCode(code);
        String n = normalizeName(name);
        if (params.findByCode(c).isPresent()) {
            throw new IllegalArgumentException("编码已存在：" + c);
        }
        try {
            return params.insert(c, n, blankToNull(value), actor());
        } catch (DuplicateKeyException ex) {
            throw new IllegalArgumentException("编码已存在：" + c);
        }
    }

    public RsReportParam update(long id, String code, String name, String value) {
        String c = normalizeCode(code);
        String n = normalizeName(name);
        params.findById(id).orElseThrow(() -> new IllegalArgumentException("参数不存在"));
        params.findByCode(c).ifPresent(existing -> {
            if (existing.id() != id) {
                throw new IllegalArgumentException("编码已存在：" + c);
            }
        });
        try {
            return params.update(id, c, n, blankToNull(value), actor());
        } catch (DuplicateKeyException ex) {
            throw new IllegalArgumentException("编码已存在：" + c);
        }
    }

    public void delete(long id) {
        params.delete(id);
    }

    private static String normalizeCode(String code) {
        String c = code == null ? "" : code.trim();
        if (c.isEmpty()) {
            throw new IllegalArgumentException("编码不能为空");
        }
        if (c.length() > 64) {
            throw new IllegalArgumentException("编码过长");
        }
        return c;
    }

    private static String normalizeName(String name) {
        String n = name == null ? "" : name.trim();
        if (n.isEmpty()) {
            throw new IllegalArgumentException("名称不能为空");
        }
        if (n.length() > 128) {
            throw new IllegalArgumentException("名称过长");
        }
        return n;
    }

    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String v = value.trim();
        return v.isEmpty() ? null : v;
    }

    private String actor() {
        try {
            return auth.currentUser().displayName();
        } catch (Exception ex) {
            return null;
        }
    }
}