package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.velocity.util.DuckType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AfterEachInvocation;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/**
 * DuckType caches, per Types value, the method it found for each class in a plain HashMap that every rendering thread
 * reads and writes. Each round clears the cache, then 8 threads evaluate #if-style emptiness (DuckType.asEmpty) of
 * the same 256 objects of 256 different classes, each starting at a random offset. Afterwards the EMPTY cache must
 * hold all 256 classes, and every answer must have been "not empty".
 */
class DuckTypeCacheProbeTest {
    public static final class C0 { public boolean isEmpty() { return false; } }
    public static final class C1 { public boolean isEmpty() { return false; } }
    public static final class C2 { public boolean isEmpty() { return false; } }
    public static final class C3 { public boolean isEmpty() { return false; } }
    public static final class C4 { public boolean isEmpty() { return false; } }
    public static final class C5 { public boolean isEmpty() { return false; } }
    public static final class C6 { public boolean isEmpty() { return false; } }
    public static final class C7 { public boolean isEmpty() { return false; } }
    public static final class C8 { public boolean isEmpty() { return false; } }
    public static final class C9 { public boolean isEmpty() { return false; } }
    public static final class C10 { public boolean isEmpty() { return false; } }
    public static final class C11 { public boolean isEmpty() { return false; } }
    public static final class C12 { public boolean isEmpty() { return false; } }
    public static final class C13 { public boolean isEmpty() { return false; } }
    public static final class C14 { public boolean isEmpty() { return false; } }
    public static final class C15 { public boolean isEmpty() { return false; } }
    public static final class C16 { public boolean isEmpty() { return false; } }
    public static final class C17 { public boolean isEmpty() { return false; } }
    public static final class C18 { public boolean isEmpty() { return false; } }
    public static final class C19 { public boolean isEmpty() { return false; } }
    public static final class C20 { public boolean isEmpty() { return false; } }
    public static final class C21 { public boolean isEmpty() { return false; } }
    public static final class C22 { public boolean isEmpty() { return false; } }
    public static final class C23 { public boolean isEmpty() { return false; } }
    public static final class C24 { public boolean isEmpty() { return false; } }
    public static final class C25 { public boolean isEmpty() { return false; } }
    public static final class C26 { public boolean isEmpty() { return false; } }
    public static final class C27 { public boolean isEmpty() { return false; } }
    public static final class C28 { public boolean isEmpty() { return false; } }
    public static final class C29 { public boolean isEmpty() { return false; } }
    public static final class C30 { public boolean isEmpty() { return false; } }
    public static final class C31 { public boolean isEmpty() { return false; } }
    public static final class C32 { public boolean isEmpty() { return false; } }
    public static final class C33 { public boolean isEmpty() { return false; } }
    public static final class C34 { public boolean isEmpty() { return false; } }
    public static final class C35 { public boolean isEmpty() { return false; } }
    public static final class C36 { public boolean isEmpty() { return false; } }
    public static final class C37 { public boolean isEmpty() { return false; } }
    public static final class C38 { public boolean isEmpty() { return false; } }
    public static final class C39 { public boolean isEmpty() { return false; } }
    public static final class C40 { public boolean isEmpty() { return false; } }
    public static final class C41 { public boolean isEmpty() { return false; } }
    public static final class C42 { public boolean isEmpty() { return false; } }
    public static final class C43 { public boolean isEmpty() { return false; } }
    public static final class C44 { public boolean isEmpty() { return false; } }
    public static final class C45 { public boolean isEmpty() { return false; } }
    public static final class C46 { public boolean isEmpty() { return false; } }
    public static final class C47 { public boolean isEmpty() { return false; } }
    public static final class C48 { public boolean isEmpty() { return false; } }
    public static final class C49 { public boolean isEmpty() { return false; } }
    public static final class C50 { public boolean isEmpty() { return false; } }
    public static final class C51 { public boolean isEmpty() { return false; } }
    public static final class C52 { public boolean isEmpty() { return false; } }
    public static final class C53 { public boolean isEmpty() { return false; } }
    public static final class C54 { public boolean isEmpty() { return false; } }
    public static final class C55 { public boolean isEmpty() { return false; } }
    public static final class C56 { public boolean isEmpty() { return false; } }
    public static final class C57 { public boolean isEmpty() { return false; } }
    public static final class C58 { public boolean isEmpty() { return false; } }
    public static final class C59 { public boolean isEmpty() { return false; } }
    public static final class C60 { public boolean isEmpty() { return false; } }
    public static final class C61 { public boolean isEmpty() { return false; } }
    public static final class C62 { public boolean isEmpty() { return false; } }
    public static final class C63 { public boolean isEmpty() { return false; } }
    public static final class C64 { public boolean isEmpty() { return false; } }
    public static final class C65 { public boolean isEmpty() { return false; } }
    public static final class C66 { public boolean isEmpty() { return false; } }
    public static final class C67 { public boolean isEmpty() { return false; } }
    public static final class C68 { public boolean isEmpty() { return false; } }
    public static final class C69 { public boolean isEmpty() { return false; } }
    public static final class C70 { public boolean isEmpty() { return false; } }
    public static final class C71 { public boolean isEmpty() { return false; } }
    public static final class C72 { public boolean isEmpty() { return false; } }
    public static final class C73 { public boolean isEmpty() { return false; } }
    public static final class C74 { public boolean isEmpty() { return false; } }
    public static final class C75 { public boolean isEmpty() { return false; } }
    public static final class C76 { public boolean isEmpty() { return false; } }
    public static final class C77 { public boolean isEmpty() { return false; } }
    public static final class C78 { public boolean isEmpty() { return false; } }
    public static final class C79 { public boolean isEmpty() { return false; } }
    public static final class C80 { public boolean isEmpty() { return false; } }
    public static final class C81 { public boolean isEmpty() { return false; } }
    public static final class C82 { public boolean isEmpty() { return false; } }
    public static final class C83 { public boolean isEmpty() { return false; } }
    public static final class C84 { public boolean isEmpty() { return false; } }
    public static final class C85 { public boolean isEmpty() { return false; } }
    public static final class C86 { public boolean isEmpty() { return false; } }
    public static final class C87 { public boolean isEmpty() { return false; } }
    public static final class C88 { public boolean isEmpty() { return false; } }
    public static final class C89 { public boolean isEmpty() { return false; } }
    public static final class C90 { public boolean isEmpty() { return false; } }
    public static final class C91 { public boolean isEmpty() { return false; } }
    public static final class C92 { public boolean isEmpty() { return false; } }
    public static final class C93 { public boolean isEmpty() { return false; } }
    public static final class C94 { public boolean isEmpty() { return false; } }
    public static final class C95 { public boolean isEmpty() { return false; } }
    public static final class C96 { public boolean isEmpty() { return false; } }
    public static final class C97 { public boolean isEmpty() { return false; } }
    public static final class C98 { public boolean isEmpty() { return false; } }
    public static final class C99 { public boolean isEmpty() { return false; } }
    public static final class C100 { public boolean isEmpty() { return false; } }
    public static final class C101 { public boolean isEmpty() { return false; } }
    public static final class C102 { public boolean isEmpty() { return false; } }
    public static final class C103 { public boolean isEmpty() { return false; } }
    public static final class C104 { public boolean isEmpty() { return false; } }
    public static final class C105 { public boolean isEmpty() { return false; } }
    public static final class C106 { public boolean isEmpty() { return false; } }
    public static final class C107 { public boolean isEmpty() { return false; } }
    public static final class C108 { public boolean isEmpty() { return false; } }
    public static final class C109 { public boolean isEmpty() { return false; } }
    public static final class C110 { public boolean isEmpty() { return false; } }
    public static final class C111 { public boolean isEmpty() { return false; } }
    public static final class C112 { public boolean isEmpty() { return false; } }
    public static final class C113 { public boolean isEmpty() { return false; } }
    public static final class C114 { public boolean isEmpty() { return false; } }
    public static final class C115 { public boolean isEmpty() { return false; } }
    public static final class C116 { public boolean isEmpty() { return false; } }
    public static final class C117 { public boolean isEmpty() { return false; } }
    public static final class C118 { public boolean isEmpty() { return false; } }
    public static final class C119 { public boolean isEmpty() { return false; } }
    public static final class C120 { public boolean isEmpty() { return false; } }
    public static final class C121 { public boolean isEmpty() { return false; } }
    public static final class C122 { public boolean isEmpty() { return false; } }
    public static final class C123 { public boolean isEmpty() { return false; } }
    public static final class C124 { public boolean isEmpty() { return false; } }
    public static final class C125 { public boolean isEmpty() { return false; } }
    public static final class C126 { public boolean isEmpty() { return false; } }
    public static final class C127 { public boolean isEmpty() { return false; } }
    public static final class C128 { public boolean isEmpty() { return false; } }
    public static final class C129 { public boolean isEmpty() { return false; } }
    public static final class C130 { public boolean isEmpty() { return false; } }
    public static final class C131 { public boolean isEmpty() { return false; } }
    public static final class C132 { public boolean isEmpty() { return false; } }
    public static final class C133 { public boolean isEmpty() { return false; } }
    public static final class C134 { public boolean isEmpty() { return false; } }
    public static final class C135 { public boolean isEmpty() { return false; } }
    public static final class C136 { public boolean isEmpty() { return false; } }
    public static final class C137 { public boolean isEmpty() { return false; } }
    public static final class C138 { public boolean isEmpty() { return false; } }
    public static final class C139 { public boolean isEmpty() { return false; } }
    public static final class C140 { public boolean isEmpty() { return false; } }
    public static final class C141 { public boolean isEmpty() { return false; } }
    public static final class C142 { public boolean isEmpty() { return false; } }
    public static final class C143 { public boolean isEmpty() { return false; } }
    public static final class C144 { public boolean isEmpty() { return false; } }
    public static final class C145 { public boolean isEmpty() { return false; } }
    public static final class C146 { public boolean isEmpty() { return false; } }
    public static final class C147 { public boolean isEmpty() { return false; } }
    public static final class C148 { public boolean isEmpty() { return false; } }
    public static final class C149 { public boolean isEmpty() { return false; } }
    public static final class C150 { public boolean isEmpty() { return false; } }
    public static final class C151 { public boolean isEmpty() { return false; } }
    public static final class C152 { public boolean isEmpty() { return false; } }
    public static final class C153 { public boolean isEmpty() { return false; } }
    public static final class C154 { public boolean isEmpty() { return false; } }
    public static final class C155 { public boolean isEmpty() { return false; } }
    public static final class C156 { public boolean isEmpty() { return false; } }
    public static final class C157 { public boolean isEmpty() { return false; } }
    public static final class C158 { public boolean isEmpty() { return false; } }
    public static final class C159 { public boolean isEmpty() { return false; } }
    public static final class C160 { public boolean isEmpty() { return false; } }
    public static final class C161 { public boolean isEmpty() { return false; } }
    public static final class C162 { public boolean isEmpty() { return false; } }
    public static final class C163 { public boolean isEmpty() { return false; } }
    public static final class C164 { public boolean isEmpty() { return false; } }
    public static final class C165 { public boolean isEmpty() { return false; } }
    public static final class C166 { public boolean isEmpty() { return false; } }
    public static final class C167 { public boolean isEmpty() { return false; } }
    public static final class C168 { public boolean isEmpty() { return false; } }
    public static final class C169 { public boolean isEmpty() { return false; } }
    public static final class C170 { public boolean isEmpty() { return false; } }
    public static final class C171 { public boolean isEmpty() { return false; } }
    public static final class C172 { public boolean isEmpty() { return false; } }
    public static final class C173 { public boolean isEmpty() { return false; } }
    public static final class C174 { public boolean isEmpty() { return false; } }
    public static final class C175 { public boolean isEmpty() { return false; } }
    public static final class C176 { public boolean isEmpty() { return false; } }
    public static final class C177 { public boolean isEmpty() { return false; } }
    public static final class C178 { public boolean isEmpty() { return false; } }
    public static final class C179 { public boolean isEmpty() { return false; } }
    public static final class C180 { public boolean isEmpty() { return false; } }
    public static final class C181 { public boolean isEmpty() { return false; } }
    public static final class C182 { public boolean isEmpty() { return false; } }
    public static final class C183 { public boolean isEmpty() { return false; } }
    public static final class C184 { public boolean isEmpty() { return false; } }
    public static final class C185 { public boolean isEmpty() { return false; } }
    public static final class C186 { public boolean isEmpty() { return false; } }
    public static final class C187 { public boolean isEmpty() { return false; } }
    public static final class C188 { public boolean isEmpty() { return false; } }
    public static final class C189 { public boolean isEmpty() { return false; } }
    public static final class C190 { public boolean isEmpty() { return false; } }
    public static final class C191 { public boolean isEmpty() { return false; } }
    public static final class C192 { public boolean isEmpty() { return false; } }
    public static final class C193 { public boolean isEmpty() { return false; } }
    public static final class C194 { public boolean isEmpty() { return false; } }
    public static final class C195 { public boolean isEmpty() { return false; } }
    public static final class C196 { public boolean isEmpty() { return false; } }
    public static final class C197 { public boolean isEmpty() { return false; } }
    public static final class C198 { public boolean isEmpty() { return false; } }
    public static final class C199 { public boolean isEmpty() { return false; } }
    public static final class C200 { public boolean isEmpty() { return false; } }
    public static final class C201 { public boolean isEmpty() { return false; } }
    public static final class C202 { public boolean isEmpty() { return false; } }
    public static final class C203 { public boolean isEmpty() { return false; } }
    public static final class C204 { public boolean isEmpty() { return false; } }
    public static final class C205 { public boolean isEmpty() { return false; } }
    public static final class C206 { public boolean isEmpty() { return false; } }
    public static final class C207 { public boolean isEmpty() { return false; } }
    public static final class C208 { public boolean isEmpty() { return false; } }
    public static final class C209 { public boolean isEmpty() { return false; } }
    public static final class C210 { public boolean isEmpty() { return false; } }
    public static final class C211 { public boolean isEmpty() { return false; } }
    public static final class C212 { public boolean isEmpty() { return false; } }
    public static final class C213 { public boolean isEmpty() { return false; } }
    public static final class C214 { public boolean isEmpty() { return false; } }
    public static final class C215 { public boolean isEmpty() { return false; } }
    public static final class C216 { public boolean isEmpty() { return false; } }
    public static final class C217 { public boolean isEmpty() { return false; } }
    public static final class C218 { public boolean isEmpty() { return false; } }
    public static final class C219 { public boolean isEmpty() { return false; } }
    public static final class C220 { public boolean isEmpty() { return false; } }
    public static final class C221 { public boolean isEmpty() { return false; } }
    public static final class C222 { public boolean isEmpty() { return false; } }
    public static final class C223 { public boolean isEmpty() { return false; } }
    public static final class C224 { public boolean isEmpty() { return false; } }
    public static final class C225 { public boolean isEmpty() { return false; } }
    public static final class C226 { public boolean isEmpty() { return false; } }
    public static final class C227 { public boolean isEmpty() { return false; } }
    public static final class C228 { public boolean isEmpty() { return false; } }
    public static final class C229 { public boolean isEmpty() { return false; } }
    public static final class C230 { public boolean isEmpty() { return false; } }
    public static final class C231 { public boolean isEmpty() { return false; } }
    public static final class C232 { public boolean isEmpty() { return false; } }
    public static final class C233 { public boolean isEmpty() { return false; } }
    public static final class C234 { public boolean isEmpty() { return false; } }
    public static final class C235 { public boolean isEmpty() { return false; } }
    public static final class C236 { public boolean isEmpty() { return false; } }
    public static final class C237 { public boolean isEmpty() { return false; } }
    public static final class C238 { public boolean isEmpty() { return false; } }
    public static final class C239 { public boolean isEmpty() { return false; } }
    public static final class C240 { public boolean isEmpty() { return false; } }
    public static final class C241 { public boolean isEmpty() { return false; } }
    public static final class C242 { public boolean isEmpty() { return false; } }
    public static final class C243 { public boolean isEmpty() { return false; } }
    public static final class C244 { public boolean isEmpty() { return false; } }
    public static final class C245 { public boolean isEmpty() { return false; } }
    public static final class C246 { public boolean isEmpty() { return false; } }
    public static final class C247 { public boolean isEmpty() { return false; } }
    public static final class C248 { public boolean isEmpty() { return false; } }
    public static final class C249 { public boolean isEmpty() { return false; } }
    public static final class C250 { public boolean isEmpty() { return false; } }
    public static final class C251 { public boolean isEmpty() { return false; } }
    public static final class C252 { public boolean isEmpty() { return false; } }
    public static final class C253 { public boolean isEmpty() { return false; } }
    public static final class C254 { public boolean isEmpty() { return false; } }
    public static final class C255 { public boolean isEmpty() { return false; } }

    static final Object[] VALUES = {new C0(), new C1(), new C2(), new C3(), new C4(), new C5(), new C6(), new C7(), new C8(), new C9(), new C10(), new C11(), new C12(), new C13(), new C14(), new C15(), new C16(), new C17(), new C18(), new C19(), new C20(), new C21(), new C22(), new C23(), new C24(), new C25(), new C26(), new C27(), new C28(), new C29(), new C30(), new C31(), new C32(), new C33(), new C34(), new C35(), new C36(), new C37(), new C38(), new C39(), new C40(), new C41(), new C42(), new C43(), new C44(), new C45(), new C46(), new C47(), new C48(), new C49(), new C50(), new C51(), new C52(), new C53(), new C54(), new C55(), new C56(), new C57(), new C58(), new C59(), new C60(), new C61(), new C62(), new C63(), new C64(), new C65(), new C66(), new C67(), new C68(), new C69(), new C70(), new C71(), new C72(), new C73(), new C74(), new C75(), new C76(), new C77(), new C78(), new C79(), new C80(), new C81(), new C82(), new C83(), new C84(), new C85(), new C86(), new C87(), new C88(), new C89(), new C90(), new C91(), new C92(), new C93(), new C94(), new C95(), new C96(), new C97(), new C98(), new C99(), new C100(), new C101(), new C102(), new C103(), new C104(), new C105(), new C106(), new C107(), new C108(), new C109(), new C110(), new C111(), new C112(), new C113(), new C114(), new C115(), new C116(), new C117(), new C118(), new C119(), new C120(), new C121(), new C122(), new C123(), new C124(), new C125(), new C126(), new C127(), new C128(), new C129(), new C130(), new C131(), new C132(), new C133(), new C134(), new C135(), new C136(), new C137(), new C138(), new C139(), new C140(), new C141(), new C142(), new C143(), new C144(), new C145(), new C146(), new C147(), new C148(), new C149(), new C150(), new C151(), new C152(), new C153(), new C154(), new C155(), new C156(), new C157(), new C158(), new C159(), new C160(), new C161(), new C162(), new C163(), new C164(), new C165(), new C166(), new C167(), new C168(), new C169(), new C170(), new C171(), new C172(), new C173(), new C174(), new C175(), new C176(), new C177(), new C178(), new C179(), new C180(), new C181(), new C182(), new C183(), new C184(), new C185(), new C186(), new C187(), new C188(), new C189(), new C190(), new C191(), new C192(), new C193(), new C194(), new C195(), new C196(), new C197(), new C198(), new C199(), new C200(), new C201(), new C202(), new C203(), new C204(), new C205(), new C206(), new C207(), new C208(), new C209(), new C210(), new C211(), new C212(), new C213(), new C214(), new C215(), new C216(), new C217(), new C218(), new C219(), new C220(), new C221(), new C222(), new C223(), new C224(), new C225(), new C226(), new C227(), new C228(), new C229(), new C230(), new C231(), new C232(), new C233(), new C234(), new C235(), new C236(), new C237(), new C238(), new C239(), new C240(), new C241(), new C242(), new C243(), new C244(), new C245(), new C246(), new C247(), new C248(), new C249(), new C250(), new C251(), new C252(), new C253(), new C254(), new C255()};
    static Map<?, ?> emptyCache;
    static final AtomicInteger rounds = new AtomicInteger(), roundsWithLostEntries = new AtomicInteger(), lostEntries = new AtomicInteger(),
            wrongAnswers = new AtomicInteger(), errors = new AtomicInteger();

    @BeforeAll
    static void findTheCache() throws Exception {
        Class<?> types = Class.forName("org.apache.velocity.util.DuckType$Types");
        Field cache = types.getDeclaredField("cache");
        cache.setAccessible(true);
        for (Object type : types.getEnumConstants()) {
            if (((Enum<?>) type).name().equals("EMPTY")) {
                emptyCache = (Map<?, ?>) cache.get(type);
            }
        }
    }

    @BeforeEachInvocation
    void clearTheCache() {
        DuckType.clearCache();
    }

    @AsyncTest(threads = 8, invocations = 200, timeoutMs = 300_000)
    void evaluateEmptiness() {
        int start = ThreadLocalRandom.current().nextInt(VALUES.length);
        for (int i = 0; i < VALUES.length; i++) {
            try {
                if (DuckType.asEmpty(VALUES[(start + i) % VALUES.length])) {
                    wrongAnswers.incrementAndGet();
                }
            } catch (RuntimeException e) {
                errors.incrementAndGet();
            }
        }
    }

    @AfterEachInvocation
    void everyClassIsCached() {
        rounds.incrementAndGet();
        int lost = VALUES.length - emptyCache.size();
        if (lost != 0) {
            roundsWithLostEntries.incrementAndGet();
            lostEntries.addAndGet(lost);
        }
    }

    @AfterAll
    static void report() {
        System.out.println("RESULT rounds=" + rounds + " roundsWithLostCacheEntries=" + roundsWithLostEntries + " lostEntries=" + lostEntries
                + " wrongAnswers=" + wrongAnswers + " errors=" + errors);
        assertEquals(0, wrongAnswers.get() + errors.get(), "wrong answers or exceptions from DuckType.asEmpty");
        assertEquals(0, roundsWithLostEntries.get(), "rounds in which concurrent puts lost DuckType cache entries");
    }
}
