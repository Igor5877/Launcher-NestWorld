package pro.gravit.launchserver.modules.cloudflarepurge;

import org.jline.reader.Candidate;
import pro.gravit.utils.command.Command;
import pro.gravit.utils.command.CommandHandler;

import java.util.List;

/**
 * Runs the wrapped command unchanged and only then calls the hook. If the command throws, the hook is not called and the
 * exception goes up as before. A failing hook never turns a successful command into a failed one.
 */
public class PurgeOnSuccessCommand extends Command {
    private final Command original;
    private final Runnable afterSuccess;

    public PurgeOnSuccessCommand(Command original, Runnable afterSuccess) {
        // the same map: subcommands (sync updates, sync profiles...) and anything added to it later keep working
        super(original.childCommands);
        this.original = original;
        this.afterSuccess = afterSuccess;
    }

    public Command original() {
        return original;
    }

    @Override
    public String getArgsDescription() {
        return original.getArgsDescription();
    }

    @Override
    public String getUsageDescription() {
        return original.getUsageDescription();
    }

    @Override
    public Candidate buildCandidate(CommandHandler.Category category, String commandName) {
        return original.buildCandidate(category, commandName);
    }

    @Override
    public List<Candidate> complete(List<String> words, int wordIndex, String word) {
        return original.complete(words, wordIndex, word);
    }

    @Override
    public void invoke(String... args) throws Exception {
        original.invoke(args);
        try {
            afterSuccess.run();
        } catch (RuntimeException ignored) {
            // the hook only schedules a purge and logs its own problems
        }
    }
}
