package com.coloop.tool.builtin;

import java.util.List;

/** (lines added, lines removed) between two texts, LCS-based like {@code git diff --numstat}. */
final class LineDiff {
    private LineDiff() {
    }

    static long[] count(String oldText, String newText) {
        List<String> a = oldText.isEmpty() ? List.of() : List.of(oldText.split("\n", -1));
        List<String> b = newText.isEmpty() ? List.of() : List.of(newText.split("\n", -1));
        if ((long) a.size() * b.size() > 4_000_000L) { // too big for LCS: approximate
            return new long[]{b.size(), a.size()};
        }
        int[][] dp = new int[a.size() + 1][b.size() + 1];
        for (int i = a.size() - 1; i >= 0; i--) {
            for (int j = b.size() - 1; j >= 0; j--) {
                dp[i][j] = a.get(i).equals(b.get(j)) ? dp[i + 1][j + 1] + 1 : Math.max(dp[i + 1][j], dp[i][j + 1]);
            }
        }
        int common = dp[0][0];
        return new long[]{b.size() - common, a.size() - common};
    }
}
