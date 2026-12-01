package pro.gravit.launchserver.modules.cloudflarepurge;

import org.junit.jupiter.api.Test;
import pro.gravit.utils.command.Command;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class PurgeOnSuccessCommandTest {
    private static class Recorder extends Command {
        final List<String> calls = new ArrayList<>();
        boolean fail;

        @Override
        public String getArgsDescription() {
            return "[args]";
        }

        @Override
        public String getUsageDescription() {
            return "usage";
        }

        @Override
        public void invoke(String... args) throws Exception {
            calls.add(String.join(" ", args));
            if (fail) throw new IllegalStateException("boom");
        }
    }

    @Test
    void runsOriginalWithSameArgsThenHook() throws Exception {
        Recorder original = new Recorder();
        AtomicInteger hook = new AtomicInteger();
        new PurgeOnSuccessCommand(original, hook::incrementAndGet).invoke("profiles", "x");
        assertEquals(List.of("profiles x"), original.calls);
        assertEquals(1, hook.get());
    }

    @Test
    void failedCommandKeepsItsExceptionAndSkipsHook() {
        Recorder original = new Recorder();
        original.fail = true;
        AtomicInteger hook = new AtomicInteger();
        assertThrows(IllegalStateException.class, () -> new PurgeOnSuccessCommand(original, hook::incrementAndGet).invoke());
        assertEquals(0, hook.get());
    }

    @Test
    void failingHookDoesNotFailCommand() {
        Recorder original = new Recorder();
        assertDoesNotThrow(() -> new PurgeOnSuccessCommand(original, () -> {
            throw new RuntimeException("hook");
        }).invoke());
        assertEquals(1, original.calls.size());
    }

    @Test
    void subcommandsAndDescriptionsAreTheOriginals() throws Exception {
        Recorder original = new Recorder();
        Recorder child = new Recorder();
        original.childCommands.put("child", child);
        PurgeOnSuccessCommand wrapper = new PurgeOnSuccessCommand(original, () -> {
        });
        assertSame(original.childCommands, wrapper.childCommands);
        assertEquals("[args]", wrapper.getArgsDescription());
        assertEquals("usage", wrapper.getUsageDescription());
        // a subcommand added to the original after wrapping is seen too
        original.childCommands.put("late", child);
        assertSame(child, wrapper.childCommands.get("late"));
    }

    /**
     * The way the module installs the wrapper: the original sits in a category, the wrapper in the base category.
     */
    @Test
    void wrapperInBaseCategoryShadowsCategoryCommandInTheRealHandler() throws Exception {
        pro.gravit.utils.command.CommandHandler handler = new pro.gravit.utils.command.CommandHandler() {
            @Override
            public String readLine() {
                return null;
            }

            @Override
            public void bell() {
            }

            @Override
            public void clear() {
            }
        };
        Recorder original = new Recorder();
        Recorder sub = new Recorder();
        original.childCommands.put("profiles", sub);
        var category = new pro.gravit.utils.command.BaseCommandCategory();
        category.registerCommand("sync", original);
        handler.registerCategory(new pro.gravit.utils.command.CommandHandler.Category(category, "updates"));

        AtomicInteger hook = new AtomicInteger();
        handler.registerCommand("sync", new PurgeOnSuccessCommand(handler.findCommand("sync"), hook::incrementAndGet));

        assertInstanceOf(PurgeOnSuccessCommand.class, handler.findCommand("sync"));
        handler.eval(new String[]{"sync", "profiles"}, false);
        assertEquals(1, hook.get());
        // the original (a Recorder here) was invoked through the wrapper with the arguments after the command name
        assertEquals(List.of("profiles"), original.calls);
    }
}
