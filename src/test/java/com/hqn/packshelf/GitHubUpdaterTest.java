package com.hqn.packshelf;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 版本比较：tag 可带 v 前缀、可有多段、可带非数字后缀。 */
class GitHubUpdaterTest {

    @Test
    void newerPatchWins() {
        assertTrue(GitHubUpdater.isNewer("v0.1.1", "0.1.0"));
        assertFalse(GitHubUpdater.isNewer("v0.1.0", "0.1.0"));
        assertFalse(GitHubUpdater.isNewer("v0.0.9", "0.1.0"));
    }

    @Test
    void numericNotLexicographic() {
        assertTrue(GitHubUpdater.isNewer("1.10.0", "1.9.9"));
        assertTrue(GitHubUpdater.isNewer("0.10", "0.9"));
    }

    @Test
    void shorterVersionIsPaddedWithZero() {
        assertFalse(GitHubUpdater.isNewer("1.0", "1.0.0"));
        assertTrue(GitHubUpdater.isNewer("1.0.1", "1.0"));
    }

    @Test
    void nonNumericSuffixIgnored() {
        assertFalse(GitHubUpdater.isNewer("v1.0.0-rc1", "1.0.0"));
        assertTrue(GitHubUpdater.isNewer("v1.0.1-rc1", "1.0.0"));
    }

    @Test
    void nullAndEmptyAreSafe() {
        assertFalse(GitHubUpdater.isNewer(null, "1.0.0"));
        assertFalse(GitHubUpdater.isNewer("", "0.0.0"));
        assertTrue(GitHubUpdater.isNewer("0.0.1", ""));
    }

    @Test
    void numbersExtractsCoreVersionSegments() {
        assertEquals(List.of(1, 2, 3), GitHubUpdater.numbers("v1.2.3"));
        // 预发布/构建后缀不参与比较（否则 rc1 会被当成比正式版新）
        assertEquals(List.of(1, 2, 3), GitHubUpdater.numbers("1.2.3-beta.4"));
        assertEquals(List.of(2, 0, 0), GitHubUpdater.numbers("v2.0.0+build.7"));
        assertEquals(List.of(), GitHubUpdater.numbers(""));
        assertEquals(List.of(), GitHubUpdater.numbers(null));
    }
}
