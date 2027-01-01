package se.deversity.asynctest.agent;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentOptionsTest {

    @Test
    void parse_nullArgs_yieldsEmptyLists() {
        AgentOptions options = AgentOptions.parse(null);
        assertTrue(options.includes().isEmpty(), "null args must produce no includes");
        assertTrue(options.excludes().isEmpty(), "null args must produce no excludes");
    }

    @Test
    void parse_emptyArgs_yieldsEmptyLists() {
        AgentOptions options = AgentOptions.parse("");
        assertTrue(options.includes().isEmpty());
        assertTrue(options.excludes().isEmpty());
    }

    @Test
    void parse_blankArgs_yieldsEmptyLists() {
        AgentOptions options = AgentOptions.parse("   ");
        assertTrue(options.includes().isEmpty());
        assertTrue(options.excludes().isEmpty());
    }

    @Test
    void parse_singleInclude() {
        AgentOptions options = AgentOptions.parse("includes=com.myapp");
        assertEquals(List.of("com.myapp"), options.includes());
        assertTrue(options.excludes().isEmpty());
    }

    @Test
    void parse_multipleIncludes_semicolonSeparatedValueList() {
        AgentOptions options = AgentOptions.parse("includes=com.myapp;com.other");
        assertEquals(List.of("com.myapp", "com.other"), options.includes());
    }

    @Test
    void parse_includesAndExcludes() {
        AgentOptions options = AgentOptions.parse("includes=com.myapp;excludes=com.myapp.dto");
        assertEquals(List.of("com.myapp"), options.includes());
        assertEquals(List.of("com.myapp.dto"), options.excludes());
    }

    @Test
    void parse_includesAndExcludes_commaSeparatedKeys() {
        AgentOptions options = AgentOptions.parse("includes=com.myapp,excludes=com.myapp.dto");
        assertEquals(List.of("com.myapp"), options.includes());
        assertEquals(List.of("com.myapp.dto"), options.excludes());
    }

    @Test
    void parse_trimsWhitespaceAroundKeysAndValues() {
        AgentOptions options = AgentOptions.parse("  includes = com.myapp ;  com.other  ");
        assertEquals(List.of("com.myapp", "com.other"), options.includes());
    }

    @Test
    void parse_keysAreCaseInsensitive() {
        AgentOptions options = AgentOptions.parse("INCLUDES=com.myapp;Excludes=com.myapp.dto");
        assertEquals(List.of("com.myapp"), options.includes());
        assertEquals(List.of("com.myapp.dto"), options.excludes());
    }

    @Test
    void parse_unknownKeysAreIgnored() {
        AgentOptions options = AgentOptions.parse("bogus=whatever,includes=com.myapp");
        assertEquals(List.of("com.myapp"), options.includes());
        assertTrue(options.excludes().isEmpty());
    }

    @Test
    void parse_emptyEntriesAreSkipped() {
        AgentOptions options = AgentOptions.parse(",;includes=com.myapp;;,,excludes=com.dto;");
        assertEquals(List.of("com.myapp"), options.includes());
        assertEquals(List.of("com.dto"), options.excludes());
    }

    @Test
    void parse_keyWithEmptyValueContributesNothing() {
        AgentOptions options = AgentOptions.parse("includes=");
        assertTrue(options.includes().isEmpty(),
                "a key with no value must not add an empty prefix");
    }

    @Test
    void parse_bareTokenBeforeAnyKeyIsIgnored() {
        AgentOptions options = AgentOptions.parse("com.stray;includes=com.myapp");
        assertEquals(List.of("com.myapp"), options.includes());
    }

    @Test
    void parse_nullArgs_debugDefaultsFalse() {
        assertFalse(AgentOptions.parse(null).debug(), "null args must leave debug off");
    }

    @Test
    void parse_debugAbsent_defaultsFalse() {
        assertFalse(AgentOptions.parse("includes=com.myapp").debug(),
                "debug must default to false when the key is absent");
    }

    @Test
    void parse_debugTrue_enablesDebug() {
        assertTrue(AgentOptions.parse("debug=true").debug());
    }

    @Test
    void parse_debugTrue_alongsideIncludesAndExcludes() {
        AgentOptions options = AgentOptions.parse("includes=com.myapp,excludes=com.myapp.dto,debug=true");
        assertEquals(List.of("com.myapp"), options.includes());
        assertEquals(List.of("com.myapp.dto"), options.excludes());
        assertTrue(options.debug());
    }

    @Test
    void parse_debugTrue_isCaseInsensitiveOnKeyAndValue() {
        assertTrue(AgentOptions.parse("DEBUG=TRUE").debug(),
                "debug key and value must be recognised case-insensitively");
    }

    @Test
    void parse_debugFalse_disablesDebug() {
        assertFalse(AgentOptions.parse("debug=false").debug());
    }

    @Test
    void parse_debugNonBooleanValue_isTreatedAsFalse() {
        assertFalse(AgentOptions.parse("debug=yes").debug(),
                "only the literal 'true' enables debug; other values fall back to false");
    }

    @Test
    void arrays_isOffByDefaultAndOnlyTheLiteralTrueEnablesIt() {
        assertFalse(AgentOptions.parse("includes=com.myapp").arrays(),
                "array weaving is opt-in (#1250)");
        assertTrue(AgentOptions.parse("includes=com.myapp,arrays=true").arrays());
        assertTrue(AgentOptions.parse("ARRAYS=TRUE").arrays(), "keys and values are case-insensitive");
        assertFalse(AgentOptions.parse("arrays=yes").arrays());
        assertFalse(AgentOptions.parse("fields=true,collections=true").arrays(),
                "fields and collections do not imply arrays");
    }

    @Test
    void synchronizedMethods_isOffByDefaultAndOnlyTheLiteralTrueEnablesIt() {
        assertFalse(AgentOptions.parse("includes=com.myapp").synchronizedMethods(),
                "a program can tell that its methods were rewritten, so it is opt-in (#2113)");
        assertTrue(AgentOptions.parse("collections=true,synchronizedMethods=true").synchronizedMethods());
        assertTrue(AgentOptions.parse("SYNCHRONIZEDMETHODS=TRUE").synchronizedMethods(), "keys and values are case-insensitive");
        assertFalse(AgentOptions.parse("synchronizedMethods=yes").synchronizedMethods());
        assertFalse(AgentOptions.parse("fields=true,collections=true,arrays=true").synchronizedMethods(),
                "the other modes do not imply it");
    }

    @Test
    void includesAndExcludes_returnImmutableLists() {
        AgentOptions options = AgentOptions.parse("includes=com.myapp;excludes=com.dto");
        assertThrowsUnsupported(() -> options.includes().add("x"));
        assertThrowsUnsupported(() -> options.excludes().add("x"));
    }

    private static void assertThrowsUnsupported(Runnable r) {
        try {
            r.run();
        } catch (UnsupportedOperationException expected) {
            return;
        }
        throw new AssertionError("expected returned list to be immutable");
    }
}
