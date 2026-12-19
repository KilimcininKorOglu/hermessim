package com.keremgok.hermessim.guard;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;
import org.junit.Test;

/**
 * The filter in front of Telecom's power service. Required behaviour: while box mode is on, a wake call never reaches
 * the service (the owner's request: no screen at the end of a call); everything else, and every wake call the filter
 * cannot judge, reaches it unchanged, with its result and its own error (the binder interface's contract).
 */
public class WakeFilterTest {
    /** The shapes of call the filter meets: the wake call, a call with a result, a call without arguments. */
    public interface Power {
        void wakeUp(long time, int reason, String details, String opPackageName) throws IOException;

        int level(int value);

        boolean isInteractive();
    }

    /** Records every call that reaches it. */
    static final class FakePower implements Power {
        final List<String> calls = new ArrayList<>();
        IOException failure;

        @Override
        public void wakeUp(long time, int reason, String details, String opPackageName) throws IOException {
            calls.add("wakeUp " + time + " " + reason + " " + details + " " + opPackageName);
            if (failure != null) {
                throw failure;
            }
        }

        @Override
        public int level(int value) {
            calls.add("level " + value);
            return value * 2;
        }

        @Override
        public boolean isInteractive() {
            calls.add("isInteractive");
            return true;
        }

        @Override
        public String toString() {
            return "fake power service";
        }
    }

    private static final String TELECOM_WAKE = "wakeUp 5 0 wakeUp com.android.server.telecom";

    private final List<String> log = new ArrayList<>();
    private final FakePower service = new FakePower();

    private Power wrap(Supplier<String> boxMode) {
        return (Power) WakeFilter.wrap(Power.class, service, boxMode, log::add);
    }

    private static void wake(Power p) throws IOException {
        p.wakeUp(5, 0, "wakeUp", "com.android.server.telecom");
    }

    @Test
    public void wakeCallIsDroppedWhileBoxModeIsOn() throws IOException {
        wake(wrap(() -> "1"));

        assertEquals(List.of(), service.calls);
        assertTrue(log.toString(), log.stream().anyMatch(l -> l.contains("dropped")));
    }

    @Test
    public void wakeCallReachesTheServiceUnchangedWhileBoxModeIsOff() throws IOException {
        wake(wrap(() -> "0"));

        assertEquals(List.of(TELECOM_WAKE), service.calls);
    }

    @Test
    public void wakeCallReachesTheServiceWhenTheBoxModeValueIsMissingOrNotOne() throws IOException {
        for (String value : Arrays.asList("", null, "yes", "true", " 1", "1 ", "11", "on")) {
            wake(wrap(() -> value));
        }

        assertEquals(8, service.calls.size());
    }

    @Test
    public void wakeCallReachesTheServiceWhenReadingBoxModeFails() throws IOException {
        wake(wrap(() -> {
            throw new IllegalStateException("property service gone");
        }));

        assertEquals(List.of(TELECOM_WAKE), service.calls);
    }

    @Test
    public void otherCallsReachTheServiceWithTheirResultWhileBoxModeIsOn() {
        Power p = wrap(() -> "1");

        assertEquals(42, p.level(21));
        assertTrue(p.isInteractive());
        assertEquals(List.of("level 21", "isInteractive"), service.calls);
    }

    @Test
    public void objectMethodsAreAnsweredByTheService() {
        Power p = wrap(() -> "1");

        assertEquals("fake power service", p.toString());
        assertEquals(service.hashCode(), p.hashCode());
        assertTrue(p.equals(service));
    }

    @Test
    public void theServicesOwnErrorComesOutUnchanged() {
        IOException died = new IOException("binder died");
        service.failure = died;
        Power p = wrap(() -> "0");

        IOException thrown = assertThrows(IOException.class, () -> wake(p));

        assertSame(died, thrown);
    }

    @Test
    public void aWrappedServiceIsNotWrappedAgain() {
        Power once = wrap(() -> "1");

        Object twice = WakeFilter.wrap(Power.class, once, () -> "1", log::add);

        assertSame(once, twice);
        assertTrue(WakeFilter.isWrapped(once));
        assertFalse(WakeFilter.isWrapped(service));
    }
}
