package com.reportstudio.ask;

import java.util.List;
import java.util.Map;

public record CompiledQuery(
        String sql,
        Map<String, String> params,
        List<String> caveats,
        String grain,
        boolean needsCompute
) {
}
