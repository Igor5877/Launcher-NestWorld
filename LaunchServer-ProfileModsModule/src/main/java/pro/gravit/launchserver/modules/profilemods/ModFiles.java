package pro.gravit.launchserver.modules.profilemods;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/**
 * File work of the module, kept apart from LaunchServer so it can be tested on a temporary directory.
 * <p>
 * The mods dir is scanned with its subdirectories (LaunchServer sends them to players too, e.g. mods/1.20.1/),
 * following symlinks like LaunchServer does. putmod always installs into the top of the mods dir.
 * A symlinked jar is moved as a link: its target is never touched.
 */
public final class ModFiles {
    /** The version starts at the first separator that is followed by a digit: "Name-0.2.1", "name_v2", "name-1.20.1-3.4". */
    private static final Pattern VERSION_START = Pattern.compile("[-_+ ]v?\\d");
    private static final String STAGED_SUFFIX = ".putmod-tmp";

    private ModFiles() {
    }

    public record Info(String name, long size, String md5, Instant modified) {
    }

    /** A jar in the mods dir: relative is its path inside mods with '/' (e.g. "1.20.1/jei.jar"). */
    public record Jar(Path path, String relative, ModIds.Result ids) {
        public String fileName() {
            return path.getFileName().toString();
        }

        public String nameKey() {
            return modKey(fileName());
        }
    }

    /** alsoRemoves: mod ids of the moved jar that the new jar does not declare, they leave the profile with it. */
    public record Move(Jar jar, String reason, Set<String> alsoRemoves) {
    }

    /**
     * What putmod would do.
     *
     * @param target       where the new jar goes
     * @param alreadyThere the target already is this exact file (same file, or same name and same md5): nothing is copied
     * @param warnings     things to check by hand; they do not stop the install
     */
    public record Plan(Path modsDir, Path source, Info sourceInfo, ModIds.Result newIds, Path target,
                       boolean alreadyThere, List<Move> moves, List<String> warnings) {
        /** Moving these jars would also remove other mods: putmod asks for --force. */
        public List<Move> removingOtherMods() {
            return moves.stream().filter(m -> !m.alsoRemoves().isEmpty()).toList();
        }
    }

    /** backupDir is null when nothing was moved. */
    public record Result(Info installed, List<Move> moved, Path backupDir) {
    }

    /** Moves one file; replaced in tests to simulate a failure. */
    interface Mover {
        void move(Path from, Path to) throws IOException;
    }

    /**
     * The mod name without the version, lower case: files with the same key are probably versions of one mod.
     * Used only for jars that declare no mod id.
     */
    public static String modKey(String fileName) {
        String name = fileName.toLowerCase(Locale.ROOT);
        if (name.endsWith(".jar")) name = name.substring(0, name.length() - 4);
        Matcher matcher = VERSION_START.matcher(name);
        return matcher.find() && matcher.start() > 0 ? name.substring(0, matcher.start()) : name;
    }

    public static Info info(Path file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("MD5");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[65536];
            for (int read; (read = in.read(buffer)) > 0; ) digest.update(buffer, 0, read);
        }
        return new Info(file.getFileName().toString(), Files.size(file), HexFormat.of().formatHex(digest.digest()),
                Files.getLastModifiedTime(file).toInstant());
    }

    /**
     * Jar files of the mods dir and its subdirectories whose relative path contains the filter (any case),
     * sorted by relative path. Empty or null filter: all of them.
     */
    public static List<Path> list(Path modsDir, String filter) throws IOException {
        String needle = filter == null ? "" : filter.toLowerCase(Locale.ROOT);
        List<Path> result = new ArrayList<>();
        Files.walkFileTree(modsDir, EnumSet.of(FileVisitOption.FOLLOW_LINKS), Integer.MAX_VALUE, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
                if (attrs.isRegularFile() && name.endsWith(".jar")
                        && relative(modsDir, file).toLowerCase(Locale.ROOT).contains(needle)) result.add(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exc) throws IOException {
                throw new IOException("Cannot read " + file + " (a symlink loop or no permission?): " + exc, exc);
            }
        });
        result.sort(Comparator.comparing(p -> relative(modsDir, p).toLowerCase(Locale.ROOT)));
        return result;
    }

    public static List<Jar> scan(Path modsDir, String filter) throws IOException {
        List<Jar> jars = new ArrayList<>();
        for (Path path : list(modsDir, filter)) jars.add(new Jar(path, relative(modsDir, path), ModIds.read(path)));
        return jars;
    }

    static String relative(Path modsDir, Path file) {
        return modsDir.relativize(file).toString().replace(file.getFileSystem().getSeparator(), "/");
    }

    /** Mod id to the jars that declare it, only ids declared by more than one jar. */
    public static Map<String, List<Jar>> duplicateIds(List<Jar> jars) {
        Map<String, List<Jar>> byId = new LinkedHashMap<>();
        for (Jar jar : jars) {
            for (String id : jar.ids().ids()) byId.computeIfAbsent(id, k -> new ArrayList<>()).add(jar);
        }
        byId.values().removeIf(list -> list.size() < 2);
        return byId;
    }

    /** Name key to the jars without mod id that share it, only keys of more than one jar. */
    public static Map<String, List<Jar>> duplicateNamesWithoutIds(List<Jar> jars) {
        Map<String, List<Jar>> byKey = new LinkedHashMap<>();
        for (Jar jar : jars) {
            if (!jar.ids().hasIds()) byKey.computeIfAbsent(jar.nameKey(), k -> new ArrayList<>()).add(jar);
        }
        byKey.values().removeIf(list -> list.size() < 2);
        return byKey;
    }

    /**
     * Reads the whole archive and checks every entry, so a truncated or damaged upload is refused.
     */
    public static void checkJar(Path source) throws IOException {
        try (ZipFile zip = new ZipFile(source.toFile())) {
            if (!zip.entries().hasMoreElements()) throw new IOException("the archive is empty");
        } catch (IOException e) {
            throw new IOException("Not a readable jar (damaged or not fully uploaded?): " + source + ": " + e.getMessage(), e);
        }
        try (ZipInputStream in = new ZipInputStream(Files.newInputStream(source))) {
            byte[] buffer = new byte[65536];
            for (ZipEntry entry; (entry = in.getNextEntry()) != null; ) {
                // ZipInputStream checks the size and CRC of each entry when it is read to the end
                while (in.read(buffer) > 0) {
                    // just read
                }
            }
        } catch (IOException e) {
            throw new IOException("Damaged jar: " + source + ": " + e.getMessage(), e);
        }
    }

    /**
     * Decides what putmod does, changes nothing.
     * Files to move: a jar with the same file name (any case: players on Windows cannot keep both), every jar
     * that shares a mod id with the new one and, only when the new jar declares no mod id, every jar with the same name key.
     */
    public static Plan plan(Path modsDir, Path source) throws IOException {
        String fileName = source.getFileName().toString();
        if (!fileName.toLowerCase(Locale.ROOT).endsWith(".jar")) throw new IOException("Not a .jar file: " + fileName);
        if (fileName.startsWith(".")) throw new IOException("Hidden file names are not allowed: " + fileName);
        if (!Files.isRegularFile(source)) throw new IOException("File not found: " + source);
        if (!Files.isDirectory(modsDir)) throw new IOException("Directory not found: " + modsDir);
        Path target = modsDir.resolve(fileName);
        boolean sourceIsTarget = Files.exists(target, LinkOption.NOFOLLOW_LINKS) && Files.isSameFile(source, target);
        if (!sourceIsTarget && source.toRealPath().startsWith(modsDir.toRealPath())) {
            throw new IOException("The jar is already inside the mods dir, but not at its top: " + source
                    + ". Copy it somewhere else and pass that path");
        }
        checkJar(source);
        Info sourceInfo = info(source);
        ModIds.Result newIds = ModIds.read(source);

        List<Jar> jars = scan(modsDir, "");
        List<Move> moves = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        boolean alreadyThere = sourceIsTarget;
        for (Jar jar : jars) {
            if (jar.path().equals(target) && !sourceIsTarget && info(jar.path()).md5().equals(sourceInfo.md5())) {
                alreadyThere = true;
            }
        }
        String key = modKey(fileName);
        for (Jar jar : jars) {
            boolean isTarget = jar.path().equals(target);
            if (isTarget && alreadyThere) continue;
            String reason = null;
            Set<String> shared = new LinkedHashSet<>(jar.ids().ids());
            shared.retainAll(newIds.ids());
            if (jar.fileName().equalsIgnoreCase(fileName)) {
                reason = "same file name";
            } else if (!shared.isEmpty()) {
                reason = "same mod id " + String.join(", ", shared);
            } else if (!newIds.hasIds() && jar.nameKey().equals(key)) {
                reason = "same name key '" + key + "' (the new jar has no mod id)";
            } else if (newIds.hasIds() && !jar.ids().hasIds() && jar.nameKey().equals(key)) {
                warnings.add(jar.relative() + " has a similar name but no readable mod id: not moved, check it by hand");
            }
            if (reason == null) continue;
            Set<String> lost = new LinkedHashSet<>(jar.ids().ids());
            lost.removeAll(newIds.ids());
            moves.add(new Move(jar, reason, Set.copyOf(lost)));
            if (!lost.isEmpty()) {
                warnings.add(jar.relative() + " also declares " + lost + ", which the new jar does not: "
                        + "moving it removes " + (lost.size() == 1 ? "that mod" : "those mods") + " from the profile");
            }
        }
        if (newIds.problem() != null) warnings.add("new jar: " + newIds.problem());
        return new Plan(modsDir, source, sourceInfo, newIds, target, alreadyThere, List.copyOf(moves), List.copyOf(warnings));
    }

    public static Result apply(Plan plan, Path backupRoot) throws IOException {
        return apply(plan, backupRoot, (from, to) -> Files.move(from, to));
    }

    /**
     * Carries out the plan. Nothing is deleted: old files go to a new dir under backupRoot.
     * Order: copy the new jar to a hidden temp file in the mods dir, move the old files away,
     * rename the temp file to its name (atomic, same dir). If any step fails, moved files are put back
     * and the temp file is removed, so the mods dir is as before; the exception says if that did not work.
     */
    static Result apply(Plan plan, Path backupRoot, Mover mover) throws IOException {
        Path modsDir = plan.modsDir();
        Path staged = null;
        if (!plan.alreadyThere()) {
            staged = modsDir.resolve("." + plan.target().getFileName() + STAGED_SUFFIX);
            Files.deleteIfExists(staged); // a leftover of an interrupted putmod, our own file
            try {
                Files.copy(plan.source(), staged);
                String md5 = info(staged).md5();
                if (!md5.equals(plan.sourceInfo().md5())) {
                    throw new IOException("the jar changed while it was copied (md5 " + md5 + ", expected "
                            + plan.sourceInfo().md5() + "): is it still uploading?");
                }
            } catch (IOException e) {
                deleteQuietly(staged);
                throw new IOException("Cannot copy the new jar into " + modsDir + ": " + e.getMessage() + ". Nothing was changed", e);
            }
        }
        Path backupDir = null;
        List<Move> moved = new ArrayList<>();
        List<Path> movedTo = new ArrayList<>();
        try {
            if (!plan.moves().isEmpty()) backupDir = createUniqueDir(backupRoot);
            for (Move move : plan.moves()) {
                Path to = backupDir.resolve(move.jar().relative());
                Files.createDirectories(to.getParent());
                if (Files.exists(to, LinkOption.NOFOLLOW_LINKS)) throw new FileAlreadyExistsException(to.toString());
                mover.move(move.jar().path(), to);
                moved.add(move);
                movedTo.add(to);
            }
            if (staged != null) {
                if (Files.exists(plan.target(), LinkOption.NOFOLLOW_LINKS)) {
                    throw new FileAlreadyExistsException(plan.target() + " is still there");
                }
                try {
                    Files.move(staged, plan.target(), StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(staged, plan.target());
                }
            }
        } catch (IOException | RuntimeException e) {
            List<String> notRestored = new ArrayList<>();
            for (int i = moved.size() - 1; i >= 0; i--) {
                try {
                    Files.move(movedTo.get(i), moved.get(i).jar().path());
                } catch (IOException | RuntimeException restoreError) {
                    notRestored.add(movedTo.get(i) + " -> " + moved.get(i).jar().path());
                }
            }
            if (staged != null) deleteQuietly(staged);
            if (backupDir != null && notRestored.isEmpty()) deleteEmptyDirs(backupDir);
            String state = notRestored.isEmpty()
                    ? "The mods dir is as it was before"
                    : "These files could NOT be put back, move them by hand: " + notRestored;
            throw new IOException("putmod failed: " + e.getMessage() + ". " + state, e);
        }
        return new Result(info(plan.target()), List.copyOf(moved), backupDir);
    }

    /** backupRoot itself, or backupRoot-2, -3... if it exists: an earlier backup is never overwritten. */
    static Path createUniqueDir(Path backupRoot) throws IOException {
        Files.createDirectories(backupRoot.getParent());
        for (int i = 1; i < 1000; i++) {
            Path dir = i == 1 ? backupRoot : backupRoot.resolveSibling(backupRoot.getFileName() + "-" + i);
            try {
                return Files.createDirectory(dir);
            } catch (FileAlreadyExistsException e) {
                // try the next name
            }
        }
        throw new IOException("Cannot create a backup dir next to " + backupRoot);
    }

    private static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
            // the temp file is hidden and replaced by the next putmod
        }
    }

    private static void deleteEmptyDirs(Path dir) {
        try (var walk = Files.walk(dir)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                // only directories: a file left there is a backup and must stay
                if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) Files.deleteIfExists(p);
            }
        } catch (IOException | RuntimeException ignored) {
            // not empty or not removable: an empty backup dir is harmless
        }
    }
}
