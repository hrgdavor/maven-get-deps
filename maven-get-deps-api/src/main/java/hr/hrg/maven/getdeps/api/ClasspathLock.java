package hr.hrg.maven.getdeps.api;

import hr.hrg.wyhash.Wyhash64;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Writes a module's resolved classpath as a classpath lock file, aligned with jcodebuddy's
 * incremental-compiler {@code classpath-lock.txt} (the {@code ClasspathLock} in
 * webview/webview-intellij-incremental): a file written here can be pointed at as-is by the
 * runners that read that format — merge-java's {@code MergeReviewTool --classpath-file} among
 * them.
 *
 * <p>The format contract is the same: one entry per line, sorted, no comments, no header, LF
 * newlines. The sort is a commit-stability requirement, not cosmetics: resolution order is an
 * implementation detail, so sorted output changes the committed bytes only when the entries
 * change, never when their order does. Each line is a Maven coordinate
 * {@code groupId:artifactId:version} for a third-party jar, or a project-root-relative
 * reference — {@code <module>/target/classes}, forward slashes — for an in-project dependency,
 * the default {@link Siblings#REFERENCE}. {@link Siblings#COORDINATE} leaves them as
 * coordinates like every other dependency, for a runner that installs the reactor itself before
 * it reads the lock.</p>
 *
 * <p>The reactor is read from the POM chain — the module's POM leads to its aggregator through
 * {@code <parent>}'s {@code relativePath}, and the aggregator's {@code <modules>} list names the
 * members, recursively — so a submodule checkout resolved alone still names its siblings. The
 * module's own artifact is left out: its build output is what the runner using the lock adds
 * itself. A sibling that lives outside the reference base keeps its coordinate rather than a
 * reference that would escape the base with {@code ..} segments.</p>
 *
 * <p>The companion is {@code <lock base>.hashes} beside the lock: one WyHash per POM in the
 * module's {@code <parent>} chain, in parent order ({@code pom.xml}, then {@code ../pom.xml},
 * …), each as {@code <16-hex-wyhash>  <path relative to the module>}. The WyHash is over the
 * file's bytes with CRLF normalised to LF — the one content hash of this repository's family, so
 * a CRLF checkout and an LF checkout hash the same. A changed companion means the lock is
 * stale: the classpath must be resolved again before the file is trusted.</p>
 */
public final class ClasspathLock {

    /** How in-project dependencies leave the lock. */
    public enum Siblings {
        /** {@code <module>/target/classes}, relative to the project root (the default). */
        REFERENCE,
        /** {@code groupId:artifactId:version}, like every other dependency. */
        COORDINATE
    }

    private ClasspathLock() {
    }

    /**
     * The lock's lines: one per resolved dependency, sorted and unique. A dependency whose
     * artifactId names a reactor module leaves the lock as a reference under the project root
     * (or as its coordinate under {@link Siblings#COORDINATE}, or when the module lives outside
     * the root or no root is given); every other dependency is its coordinate. The module's own
     * artifact is left out — the runner adds its own output.
     */
    public static List<String> lines(Path moduleDirectory, List<ArtifactDescriptor> dependencies,
            Path projectRoot, Siblings siblings) {
        Set<String> lines = new TreeSet<>();
        Path module = moduleDirectory.toAbsolutePath().normalize();
        String ownArtifact = artifactId(module.resolve("pom.xml"));
        Map<String, Path> reactor = reactorModules(module);
        Path root = projectRoot == null ? null : projectRoot.toAbsolutePath().normalize();
        for (ArtifactDescriptor dep : dependencies) {
            if (dep == null || dep.groupId() == null || dep.artifactId() == null || dep.version() == null) {
                continue;
            }
            if (dep.artifactId().equals(ownArtifact)) {
                continue;
            }
            String coordinate = dep.groupId() + ":" + dep.artifactId() + ":" + dep.version();
            Path sibling = reactor.get(dep.artifactId());
            if (sibling != null && siblings == Siblings.REFERENCE && root != null
                    && sibling.startsWith(root)) {
                lines.add(relative(root, sibling.resolve("target/classes")));
                continue;
            }
            lines.add(coordinate);
        }
        return List.copyOf(lines);
    }

    /**
     * The reactor this module belongs to, by the artifactId each member's POM declares for
     * itself: the module's own POM leads to its aggregator through {@code <parent>}'s
     * {@code relativePath}, and the aggregator's {@code <modules>} list — relative to the
     * declaring POM's directory — names the members, recursively. Never throws: a POM shape this
     * reader does not know leaves the map smaller, never the run broken.
     */
    public static Map<String, Path> reactorModules(Path moduleDirectory) {
        Path module = moduleDirectory.toAbsolutePath().normalize();
        Map<String, Path> map = new LinkedHashMap<>();
        String own = artifactId(module.resolve("pom.xml"));
        if (own != null) {
            map.put(own, module);
        }
        Path aggregator = parentPom(module.resolve("pom.xml"), module);
        walkReactor(aggregator, aggregator == null ? null : aggregator.getParent(), map,
                new LinkedHashSet<>(), 0);
        return map;
    }

    /**
     * The base the lock's references are relative to when the caller does not name one: the
     * smallest directory that contains the whole reactor — the common ancestor of the topmost
     * POM's directory and every module the reactor names. For a reactor rooted at its
     * aggregator that is the aggregator's directory; for one whose aggregator sits in its own
     * subdirectory with the members beside it (a repo whose aggregator lives in
     * {@code modules_parent/} with the members under {@code modules/}), it is the repo root —
     * which is where the readers of the lock root, so the references agree with the ones the
     * incremental compiler writes for the same module. A module naming no parent roots at its
     * own directory.
     */
    public static Path deriveRoot(Path moduleDirectory) {
        Path module = moduleDirectory.toAbsolutePath().normalize();
        Path top = null;
        Path pom = module.resolve("pom.xml");
        Path directory = pom.getParent();
        while (pom != null && Files.isRegularFile(pom)) {
            top = directory;
            pom = parentPom(pom, directory);
            if (pom != null) {
                directory = pom.getParent();
            }
        }
        if (top == null) {
            return module;
        }
        // The members are the topmost POM's own <modules> walk — reactorModules() leads a
        // MODULE to its aggregator through the parent chain and would enumerate nothing when
        // handed the aggregator itself.
        Map<String, Path> members = new LinkedHashMap<>();
        walkReactor(top.resolve("pom.xml"), top, members, new LinkedHashSet<>(), 0);
        Path root = top;
        for (Path member : members.values()) {
            Path common = commonAncestor(root, member);
            if (common == null) {
                return top;
            }
            root = common;
        }
        return root;
    }

    /** The longest common path prefix of two paths, or null when they share no root. */
    private static Path commonAncestor(Path a, Path b) {
        if (!java.util.Objects.equals(a.getRoot(), b.getRoot())) {
            return null;
        }
        while (!a.equals(b)) {
            if (a.getNameCount() >= b.getNameCount() && a.getNameCount() > 0) {
                a = a.getParent();
            } else if (b.getNameCount() > a.getNameCount()) {
                b = b.getParent();
            } else {
                return a;
            }
            if (a == null || b == null) {
                return null;
            }
        }
        return a;
    }

    /**
     * The companion's text: {@code <wyhash>  <path relative to the module>} per line, in parent
     * order. Comparing it with the file on disk is the "does the lock need regenerating" test.
     */
    public static String pomHashes(Path moduleDirectory) {
        Path root = moduleDirectory.toAbsolutePath().normalize();
        StringBuilder text = new StringBuilder();
        for (Path pom : pomFiles(root)) {
            String relative = root.relativize(pom).toString().replace('\\', '/');
            try {
                text.append(wyhashHex(pom)).append("  ").append(relative).append('\n');
            } catch (IOException unreadable) {
                text.append("unreadable  ").append(relative).append('\n');
            }
        }
        return text.toString();
    }

    /**
     * Writes the lock and its {@code .hashes} companion beside it; returns the number of entries
     * the lock has. Both are written atomically (a temporary beside the target, then moved over
     * it), UTF-8, LF endings.
     */
    public static int write(Path lockFile, Path moduleDirectory, List<ArtifactDescriptor> dependencies,
            Path projectRoot, Siblings siblings) throws IOException {
        List<String> lines = lines(moduleDirectory, dependencies, projectRoot, siblings);
        StringBuilder text = new StringBuilder();
        for (String line : lines) {
            text.append(line).append('\n');
        }
        Path file = lockFile.toAbsolutePath().normalize();
        if (file.getParent() != null) {
            Files.createDirectories(file.getParent());
        }
        writeAtomically(file, text.toString());
        writeAtomically(companionFor(file), pomHashes(moduleDirectory));
        return lines.size();
    }

    /** The lock's hashes companion: the lock's file name with its extension replaced. */
    public static Path companionFor(Path lockFile) {
        String name = lockFile.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        return lockFile.resolveSibling(base + ".hashes");
    }

    private static void walkReactor(Path pom, Path baseDirectory, Map<String, Path> map, Set<Path> visited,
            int depth) {
        if (pom == null || baseDirectory == null || depth > 6
                || !visited.add(pom.toAbsolutePath().normalize())) {
            return;
        }
        String artifact = artifactId(pom);
        if (artifact != null) {
            map.putIfAbsent(artifact, baseDirectory.toAbsolutePath().normalize());
        }
        for (String declared : modules(pom)) {
            Path child = baseDirectory.resolve(declared).normalize();
            if (child.getFileName().toString().endsWith(".xml")) {
                walkReactor(child, child.getParent(), map, visited, depth + 1);
            } else {
                walkReactor(child.resolve("pom.xml"), child, map, visited, depth + 1);
            }
        }
    }

    /** The POMs whose content decides this module's resolved classpath: its own, then each {@code <parent>} in turn. */
    static List<Path> pomFiles(Path moduleDirectory) {
        LinkedHashSet<Path> poms = new LinkedHashSet<>();
        Path pom = moduleDirectory.toAbsolutePath().normalize().resolve("pom.xml");
        while (pom != null && Files.isRegularFile(pom) && poms.add(pom)) {
            pom = parentPom(pom, pom.getParent());
        }
        return List.copyOf(poms);
    }

    /** The POM a module inherits from, from its {@code <parent>} element, or null when it names none. */
    private static Path parentPom(Path pom, Path directory) {
        String content = read(pom);
        if (content == null) {
            return null;
        }
        Matcher parent = Pattern.compile("<parent>(.*?)</parent>", Pattern.DOTALL).matcher(content);
        if (!parent.find()) {
            return null;
        }
        Matcher relative = Pattern.compile("<relativePath>\\s*([^<]+?)\\s*</relativePath>")
                .matcher(parent.group(1));
        String relativePath = relative.find() ? relative.group(1).trim() : "../pom.xml";
        if (relativePath.isEmpty()) {
            return null;
        }
        Path candidate = directory.resolve(relativePath).normalize();
        if (Files.isDirectory(candidate)) {
            candidate = candidate.resolve("pom.xml");
        }
        return Files.isRegularFile(candidate) ? candidate : null;
    }

    /** The {@code <module>} entries of one POM, in document order. */
    private static List<String> modules(Path pom) {
        List<String> modules = new ArrayList<>();
        String content = read(pom);
        if (content == null) {
            return modules;
        }
        Matcher matcher = Pattern.compile("<module>\\s*([^<]+?)\\s*</module>").matcher(content);
        while (matcher.find()) {
            String module = matcher.group(1).trim();
            if (!module.isEmpty()) {
                modules.add(module);
            }
        }
        return modules;
    }

    /**
     * The artifactId a POM declares for itself: the {@code <parent>} block's artifactId is the
     * parent's, not this module's, so the block is dropped before the first {@code <artifactId>}
     * is read.
     */
    static String artifactId(Path pom) {
        if (pom == null || !Files.isRegularFile(pom)) {
            return null;
        }
        String content = read(pom);
        if (content == null) {
            return null;
        }
        String own = content.replaceAll("(?s)<parent>.*?</parent>", "");
        Matcher matcher = Pattern.compile("<artifactId>\\s*([^<]+?)\\s*</artifactId>").matcher(own);
        return matcher.find() ? matcher.group(1).trim() : null;
    }

    /** A path under {@code root} as the reference the lock writes for it: forward slashes, root-relative. */
    static String relative(Path root, Path path) {
        return root.relativize(path).toString().replace('\\', '/');
    }

    private static String wyhashHex(Path pom) throws IOException {
        byte[] content = Files.readAllBytes(pom);
        return String.format("%016x", Wyhash64.hash(0, normalizeLineEndings(content)));
    }

    /** CRLF normalisation of the one content hash: every {@code \r\n} and lone {@code \r} becomes {@code \n}. */
    private static byte[] normalizeLineEndings(byte[] content) {
        ByteArrayOutputStream normalized = new ByteArrayOutputStream(content.length);
        for (int i = 0; i < content.length; i++) {
            byte current = content[i];
            if (current == '\r') {
                normalized.write('\n');
                if (i + 1 < content.length && content[i + 1] == '\n') {
                    i++;
                }
            } else {
                normalized.write(current);
            }
        }
        return normalized.toByteArray();
    }

    private static String read(Path pom) {
        try {
            return Files.readString(pom, StandardCharsets.UTF_8);
        } catch (IOException unreadable) {
            return null;
        }
    }

    private static void writeAtomically(Path file, String content) throws IOException {
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(temporary, content, StandardCharsets.UTF_8);
        Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
    }
}