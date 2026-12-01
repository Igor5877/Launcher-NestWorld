package pro.gravit.launchserver.modules.profilemods;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import pro.gravit.launcher.base.modules.LauncherInitContext;
import pro.gravit.launcher.base.modules.LauncherModule;
import pro.gravit.launcher.base.modules.LauncherModuleInfo;
import pro.gravit.launcher.base.profiles.ClientProfile;
import pro.gravit.launchserver.LaunchServer;
import pro.gravit.launchserver.modules.events.LaunchServerFullInitEvent;
import pro.gravit.utils.Version;
import pro.gravit.utils.command.Command;
import pro.gravit.utils.command.CommandHandler;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Console commands for the mods of a client profile:
 * modinfo shows what players get right now, putmod replaces a mod with a new version and publishes it.
 * The console splits arguments on spaces: quote a path with spaces ("/srv/new mods/x.jar") or escape them (\ ).
 */
public class ProfileModsModule extends LauncherModule {
    private static final String MODULE_NAME = "ProfileModsModule";
    private static final Version MODULE_VERSION = new Version(1, 1, 0);
    private static final String MODS_DIR = "mods";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final Object LOCK = new Object();

    private static final Function<ClientProfile, String> TITLE = ClientProfile::getTitle;
    private static final Function<ClientProfile, String> DIR = ClientProfile::getDir;
    private static final Function<ClientProfile, String> UUID = p -> String.valueOf(p.getUUID());

    private final Logger logger = LogManager.getLogger();
    private LaunchServer server;

    public ProfileModsModule() {
        super(new LauncherModuleInfo(MODULE_NAME, MODULE_VERSION));
    }

    @Override
    public void init(LauncherInitContext initContext) {
        registerEvent(this::finishInit, LaunchServerFullInitEvent.class);
    }

    private void finishInit(LaunchServerFullInitEvent event) {
        this.server = event.server;
        registerCommand("modinfo", new Command() {
            @Override
            public String getArgsDescription() {
                return "[profile] [part of the file name] [--duplicates]";
            }

            @Override
            public String getUsageDescription() {
                return "Show the mod jars players get in a profile (name, size, md5, date, mod ids) and report mods present twice";
            }

            @Override
            public void invoke(String... args) throws Exception {
                run(() -> modInfo(args));
            }
        });
        registerCommand("putmod", new Command() {
            @Override
            public String getArgsDescription() {
                return "[profile] [path to the new jar] [--dry-run] [--force]";
            }

            @Override
            public String getUsageDescription() {
                return "Put a mod jar into the profile, move other versions of the mod to updates-replaced and resync the profile";
            }

            @Override
            public void invoke(String... args) throws Exception {
                run(() -> putMod(args));
            }
        });
        logger.info("ProfileModsModule started: commands modinfo, putmod");
    }

    private interface Action {
        void run() throws IOException;
    }

    /** Expected problems are printed as one clear line, not as a stack trace. */
    private void run(Action action) {
        synchronized (LOCK) {
            try {
                action.run();
            } catch (IOException | IllegalArgumentException e) {
                logger.error(e.getMessage());
            }
        }
    }

    record Args(List<String> positional, Set<String> flags) {
        static Args parse(String[] args, Set<String> allowed) {
            List<String> positional = new ArrayList<>();
            Set<String> flags = new HashSet<>();
            for (String arg : args) {
                if (arg.startsWith("--")) {
                    if (!allowed.contains(arg)) throw new IllegalArgumentException("Unknown option " + arg + ". Options: " + allowed);
                    flags.add(arg);
                } else {
                    positional.add(arg);
                }
            }
            return new Args(positional, flags);
        }
    }

    private List<ClientProfile> profiles() {
        List<ClientProfile> list = new ArrayList<>(server.getProfiles());
        list.sort(Comparator.comparing(p -> String.valueOf(p.getTitle())));
        return list;
    }

    private ClientProfile findProfile(String query) {
        List<ClientProfile> profiles = profiles();
        ProfileLookup.Match<ClientProfile> match = ProfileLookup.find(profiles, query, TITLE, DIR, UUID);
        ClientProfile profile = match.profile();
        logger.info("Profile '{}' (dir {}, uuid {}), found by {}", profile.getTitle(), profile.getDir(), profile.getUUID(), match.rule());
        for (String note : match.notes()) logger.warn("  note: {}", note);
        List<ClientProfile> sharing = ProfileLookup.sharingDir(profiles, profile, DIR);
        if (!sharing.isEmpty()) {
            logger.warn("  note: dir {} is also used by {}: its mods are the same for all of them",
                    profile.getDir(), ProfileLookup.describe(sharing, TITLE, DIR, UUID));
        }
        return profile;
    }

    private Path modsDir(ClientProfile profile) throws IOException {
        String dirName = profile.getDir();
        if (dirName == null || dirName.isBlank()) throw new IOException("Profile '" + profile.getTitle() + "' has no dir");
        Path updates = server.updatesDir.toAbsolutePath().normalize();
        Path profileDir = updates.resolve(dirName).normalize();
        if (!profileDir.startsWith(updates) || profileDir.equals(updates)) {
            throw new IOException("Profile dir points outside of updates: " + dirName);
        }
        Path dir = profileDir.resolve(MODS_DIR);
        if (!Files.isDirectory(dir)) throw new IOException("Profile '" + profile.getTitle() + "' has no directory " + dir);
        return dir;
    }

    private void modInfo(String[] rawArgs) throws IOException {
        Args args = Args.parse(rawArgs, Set.of("--duplicates"));
        if (args.positional().isEmpty()) {
            if (!args.flags().isEmpty()) throw new IllegalArgumentException("Usage: modinfo <profile> [part of the file name] --duplicates");
            List<ClientProfile> profiles = profiles();
            for (ClientProfile profile : profiles) {
                boolean shared = !ProfileLookup.sharingDir(profiles, profile, DIR).isEmpty();
                logger.info("{} (dir {}, uuid {}){}", profile.getTitle(), profile.getDir(), profile.getUUID(), shared ? " SHARED DIR" : "");
            }
            return;
        }
        if (args.positional().size() > 2) {
            throw new IllegalArgumentException("Usage: modinfo <profile> [part of the file name] [--duplicates]");
        }
        ClientProfile profile = findProfile(args.positional().get(0));
        String filter = args.positional().size() > 1 ? args.positional().get(1) : "";
        boolean onlyDuplicates = args.flags().contains("--duplicates");
        Path dir = modsDir(profile);

        List<ModFiles.Jar> all = ModFiles.scan(dir, "");
        List<ModFiles.Jar> shown = filter.isEmpty() ? all : ModFiles.scan(dir, filter);
        Set<Path> shownPaths = new HashSet<>();
        for (ModFiles.Jar jar : shown) shownPaths.add(jar.path());
        int withIds = (int) all.stream().filter(j -> j.ids().hasIds()).count();
        logger.info("{} jar file(s) in {} ({} with mod ids, {} without){}", all.size(), dir, withIds, all.size() - withIds,
                filter.isEmpty() ? "" : ", " + shown.size() + " matching '" + filter + "'");
        if (!onlyDuplicates) {
            for (ModFiles.Jar jar : shown) {
                ModFiles.Info info = ModFiles.info(jar.path());
                logger.info("  {}  {} bytes  md5 {}  {}  {}", jar.relative(), info.size(), info.md5(),
                        TIME.format(info.modified()), describeIds(jar));
            }
        }
        int groups = 0;
        for (Map.Entry<String, List<ModFiles.Jar>> e : ModFiles.duplicateIds(all).entrySet()) {
            if (e.getValue().stream().noneMatch(j -> shownPaths.contains(j.path()))) continue;
            groups++;
            logger.warn("  DUPLICATE mod id {}: {}", e.getKey(), relatives(e.getValue()));
        }
        for (Map.Entry<String, List<ModFiles.Jar>> e : ModFiles.duplicateNamesWithoutIds(all).entrySet()) {
            if (e.getValue().stream().noneMatch(j -> shownPaths.contains(j.path()))) continue;
            groups++;
            logger.warn("  SEVERAL VERSIONS by file name '{}' (no mod id): {}", e.getKey(), relatives(e.getValue()));
        }
        if (groups == 0) logger.info("  no duplicates: every mod id is in one jar only");
        else logger.warn("  {} duplicate group(s): keep one jar of each", groups);
    }

    private static String describeIds(ModFiles.Jar jar) {
        if (jar.ids().hasIds()) return "ids " + String.join(",", jar.ids().ids());
        return "no mod id (name key " + jar.nameKey() + ")" + (jar.ids().problem() == null ? "" : ": " + jar.ids().problem());
    }

    private static List<String> relatives(List<ModFiles.Jar> jars) {
        return jars.stream().map(ModFiles.Jar::relative).toList();
    }

    private void putMod(String[] rawArgs) throws IOException {
        Args args = Args.parse(rawArgs, Set.of("--dry-run", "--force"));
        if (args.positional().size() != 2) {
            throw new IllegalArgumentException("Usage: putmod <profile> <path to the new jar> [--dry-run] [--force]. Got "
                    + args.positional().size() + " argument(s) " + args.positional()
                    + ": put a path with spaces in double quotes");
        }
        boolean dryRun = args.flags().contains("--dry-run");
        ClientProfile profile = findProfile(args.positional().get(0));
        Path dir = modsDir(profile);
        Path source = Path.of(args.positional().get(1)).toAbsolutePath().normalize();

        ModFiles.Plan plan = ModFiles.plan(dir, source);
        ModFiles.Info in = plan.sourceInfo();
        logger.info("  new jar {}  {} bytes  md5 {}  {}", in.name(), in.size(), in.md5(),
                plan.newIds().hasIds() ? "mod ids " + String.join(",", plan.newIds().ids()) + " (from " + String.join(", ", plan.newIds().sources()) + ")"
                        : "no mod id: other versions are found by file name");
        if (plan.alreadyThere()) logger.info("  {} is already in mods with this content: it is not copied", in.name());
        for (ModFiles.Move move : plan.moves()) logger.info("  move {}: {}", move.jar().relative(), move.reason());
        if (plan.moves().isEmpty()) logger.info("  nothing to move: no other version of this mod is in the profile");
        for (String warning : plan.warnings()) logger.warn("  WARNING: {}", warning);
        // next to updates, not inside: files in updates are sent to players
        Path backupRoot = server.updatesDir.toAbsolutePath().normalize().resolveSibling("updates-replaced")
                .resolve(profile.getDir()).resolve(LocalDateTime.now().format(STAMP));
        boolean force = args.flags().contains("--force");
        int risky = plan.removingOtherMods().size();
        if (dryRun) {
            if (risky > 0 && !force) logger.warn("  without --force putmod would refuse: {} jar(s) to move contain other mods too", risky);
            logger.info("  DRY RUN: nothing changed{}", plan.moves().isEmpty() ? "" : "; old files would go to " + backupRoot);
            return;
        }
        if (plan.alreadyThere() && plan.moves().isEmpty()) {
            logger.info("  nothing to do: the profile already has exactly this jar");
            return;
        }
        if (risky > 0 && !force) {
            throw new IllegalArgumentException("Nothing changed: " + risky + " jar(s) to move also contain other mods (see WARNING above). "
                    + "Check them, then repeat with --force to move them anyway");
        }
        ModFiles.Result result = ModFiles.apply(plan, backupRoot);
        logger.info("  {} {}{}", plan.alreadyThere() ? "kept" : "installed", dir.relativize(plan.target()),
                result.backupDir() == null ? "" : "; old file(s) moved to " + result.backupDir());
        try {
            server.syncUpdatesDir(Set.of(profile.getDir()));
        } catch (IOException | RuntimeException e) {
            throw new IOException("Files are in place, but the resync failed: " + e + ". Run 'sync updates " + profile.getDir() + "' by hand", e);
        }
        logger.info("  profile dir {} resynced: players get the change on the next launch", profile.getDir());
    }

    /**
     * The type of LaunchServer.commandHandler differs between LaunchServer builds, so it is read by name.
     */
    private void registerCommand(String name, Command command) {
        try {
            Object handler = LaunchServer.class.getField("commandHandler").get(server);
            ((CommandHandler) handler).registerCommand(name, command);
        } catch (ReflectiveOperationException | ClassCastException e) {
            logger.error("ProfileModsModule: cannot register the command '{}': {}", name, e.toString());
        }
    }
}
