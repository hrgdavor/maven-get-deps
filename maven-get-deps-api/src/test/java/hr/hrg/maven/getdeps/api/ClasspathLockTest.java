package hr.hrg.maven.getdeps.api;

import hr.hrg.wyhash.Wyhash64;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The classpath lock writer (`ClasspathLock`), against the format contract it aligns with:
 * jcodebuddy's incremental-compiler {@code classpath-lock.txt} — sorted coordinates for
 * third-party jars, project-root-relative {@code <module>/target/classes} references for
 * sibling modules by default, coordinates on demand, plus the WyHash POM-chain companion.
 */
class ClasspathLockTest {

    private static final String AGGREGATOR_POM = """
            <project>
              <modelVersion>4.0.0</modelVersion>
              <groupId>hr.test</groupId>
              <artifactId>agg</artifactId>
              <version>1.0.0</version>
              <packaging>pom</packaging>
              <modules>
                <module>m1</module>
                <module>m2</module>
              </modules>
            </project>
            """;

    private static String modulePom(String artifactId) {
        return """
                <project>
                  <modelVersion>4.0.0</modelVersion>
                  <parent>
                    <groupId>hr.test</groupId>
                    <artifactId>agg</artifactId>
                    <version>1.0.0</version>
                    <relativePath>../pom.xml</relativePath>
                  </parent>
                  <artifactId>%s</artifactId>
                </project>
                """.formatted(artifactId);
    }

    /** A reactor on disk: root pom (aggregator) with modules m1 and m2, each inheriting from it. */
    private static Path reactor(@TempDir Path root) throws IOException {
        Files.writeString(root.resolve("pom.xml"), AGGREGATOR_POM);
        Files.createDirectories(root.resolve("m1"));
        Files.writeString(root.resolve("m1").resolve("pom.xml"), modulePom("m1"));
        Files.createDirectories(root.resolve("m2"));
        Files.writeString(root.resolve("m2").resolve("pom.xml"), modulePom("m2"));
        return root;
    }

    private static ArtifactDescriptor dep(String group, String artifact, String version) {
        return new ArtifactDescriptor(group, artifact, version);
    }

    @Test
    @DisplayName("third-party dependencies leave the lock as coordinates, sorted and unique")
    void thirdPartyDependenciesLeaveTheLockAsCoordinates(@TempDir Path empty) {
        List<String> lines = ClasspathLock.lines(empty, List.of(
                dep("ch.qos.logback", "logback-classic", "1.4.5"),
                dep("org.slf4j", "slf4j-api", "2.0.9"),
                dep("ch.qos.logback", "logback-classic", "1.4.5"),
                dep("org.slf4j", "slf4j-api", "2.0.9")), null, ClasspathLock.Siblings.REFERENCE);
        assertEquals(List.of(
                "ch.qos.logback:logback-classic:1.4.5",
                "org.slf4j:slf4j-api:2.0.9"), lines,
                "sorted, duplicates gone — the committed bytes depend on the entries, never on the order");
    }

    @Test
    @DisplayName("a sibling module leaves the lock as a project-root-relative reference by default")
    void siblingsLeaveTheLockAsRelativeReferencesByDefault(@TempDir Path root) throws IOException {
        reactor(root);
        Path module = root.resolve("m1");
        List<String> lines = ClasspathLock.lines(module, List.of(
                dep("ch.qos.logback", "logback-classic", "1.4.5"),
                dep("hr.test", "m2", "1.0.0")), root, ClasspathLock.Siblings.REFERENCE);
        assertEquals(List.of(
                "ch.qos.logback:logback-classic:1.4.5",
                "m2/target/classes"), lines,
                "the sibling names its build output under the root; the third-party stays a coordinate");
    }

    @Test
    @DisplayName("the same sibling leaves the lock as a coordinate when asked")
    void siblingsCanBeCoordinates(@TempDir Path root) throws IOException {
        reactor(root);
        List<String> lines = ClasspathLock.lines(root.resolve("m1"), List.of(
                dep("hr.test", "m2", "1.0.0")), root, ClasspathLock.Siblings.COORDINATE);
        assertEquals(List.of("hr.test:m2:1.0.0"), lines,
                "the runner installs the reactor itself: the reference directory would be stale");
    }

    @Test
    @DisplayName("the module's own artifact is left out — the runner adds its own output")
    void theModuleOwnArtifactIsLeftOut(@TempDir Path root) throws IOException {
        reactor(root);
        List<String> lines = ClasspathLock.lines(root.resolve("m1"), List.of(
                dep("hr.test", "m1", "1.0.0"),
                dep("hr.test", "m2", "1.0.0")), root, ClasspathLock.Siblings.REFERENCE);
        assertEquals(List.of("m2/target/classes"), lines);
    }

    @Test
    @DisplayName("a sibling outside the reference base keeps its coordinate instead of an escaping reference")
    void aSiblingOutsideTheRootFallsBackToItsCoordinate(@TempDir Path root) throws IOException {
        reactor(root);
        Path narrowRoot = root.resolve("m1");
        List<String> lines = ClasspathLock.lines(root.resolve("m1"), List.of(
                dep("hr.test", "m2", "1.0.0")), narrowRoot, ClasspathLock.Siblings.REFERENCE);
        assertEquals(List.of("hr.test:m2:1.0.0"), lines,
                "m2 is not under the base: a ../-escaping reference would not resolve for the reader");
    }

    @Test
    @DisplayName("deriveRoot names the topmost ancestor directory of the pom chain")
    void deriveRootNamesTheTopmostAncestorDirectory(@TempDir Path root) throws IOException {
        reactor(root);
        assertEquals(root, ClasspathLock.deriveRoot(root.resolve("m1")),
                "the module's parent is the aggregator: the root is the aggregator's directory");
        Path standalone = root.resolve("standalone");
        Files.createDirectories(standalone);
        Files.writeString(standalone.resolve("pom.xml"), """
                <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>hr.test</groupId>
                  <artifactId>alone</artifactId>
                  <version>1.0.0</version>
                </project>
                """);
        assertEquals(standalone, ClasspathLock.deriveRoot(standalone),
                "a POM naming no parent roots at its own directory");
    }

    @Test
    @DisplayName("a reactor whose aggregator sits in its own subdirectory roots at the repo root")
    void aReactorWithTheAggregatorInItsOwnSubdirectoryRootsAtTheRepoRoot(@TempDir Path repo) throws IOException {
        // The nexios-server shape: the aggregator lives in modules_parent/, the members under
        // modules/ beside it. The topmost POM's directory is modules_parent/ — rooting there
        // would write references that escape the repo (../modules/…), while the readers of the
        // lock (the incremental compiler's classpath-lock comparison) root at the repo.
        Files.createDirectories(repo.resolve("modules_parent"));
        Files.writeString(repo.resolve("modules_parent").resolve("pom.xml"), """
                <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>hr.test</groupId>
                  <artifactId>modules-parent</artifactId>
                  <version>1.0.0</version>
                  <packaging>pom</packaging>
                  <modules>
                    <module>../modules/nexios-api</module>
                    <module>../modules/nexios-core</module>
                  </modules>
                </project>
                """);
        for (String member : new String[] { "nexios-api", "nexios-core" }) {
            Files.createDirectories(repo.resolve("modules").resolve(member));
            Files.writeString(repo.resolve("modules").resolve(member).resolve("pom.xml"), """
                    <project>
                      <modelVersion>4.0.0</modelVersion>
                      <parent>
                        <groupId>hr.test</groupId>
                        <artifactId>modules-parent</artifactId>
                        <version>1.0.0</version>
                        <relativePath>../../modules_parent/pom.xml</relativePath>
                      </parent>
                      <artifactId>%s</artifactId>
                    </project>
                    """.formatted(member));
        }
        Path api = repo.resolve("modules").resolve("nexios-api");
        assertEquals(repo, ClasspathLock.deriveRoot(api),
                "the root is the repo, not the aggregator's subdirectory");
        List<String> lines = ClasspathLock.lines(api, List.of(dep("hr.test", "nexios-core", "1.0.0")),
                ClasspathLock.deriveRoot(api), ClasspathLock.Siblings.REFERENCE);
        assertEquals(List.of("modules/nexios-core/target/classes"), lines,
                "the sibling reference is repo-relative and escapes nothing");
    }

    @Test
    @DisplayName("the reactor map names every member by the artifactId its POM declares")
    void theReactorMapNamesEveryMember(@TempDir Path root) throws IOException {
        reactor(root);
        var map = ClasspathLock.reactorModules(root.resolve("m1"));
        assertEquals(root, map.get("agg"), "the aggregator itself is a member");
        assertEquals(root.resolve("m1"), map.get("m1"));
        assertEquals(root.resolve("m2"), map.get("m2"));
    }

    @Test
    @DisplayName("the hashes companion covers the pom chain in parent order, CRLF-normalised")
    void theHashesCompanionCoversThePomChain(@TempDir Path root) throws IOException {
        reactor(root);
        Path module = root.resolve("m1");
        // The module POM on disk uses CRLF: its hash must equal the LF spelling's — the one
        // content hash normalises line endings, so a CRLF checkout and an LF checkout agree.
        String crlf = modulePom("m1").replace("\n", "\r\n");
        Files.writeString(module.resolve("pom.xml"), crlf);
        String hashes = ClasspathLock.pomHashes(module);
        String[] lines = hashes.split("\n");
        assertEquals(2, lines.length, "the module's POM and its one parent");
        assertEquals("pom.xml", lines[0].substring(18).trim(), "the module's own POM comes first");
        assertEquals("../pom.xml", lines[1].substring(18).trim(), "then the parent, relative to the module");
        assertTrue(lines[0].matches("[0-9a-f]{16}  pom\\.xml"), "16 lowercase hex, two spaces, the path: " + lines[0]);
        String expected = String.format("%016x",
                Wyhash64.hash(0, modulePom("m1").getBytes(StandardCharsets.UTF_8)));
        assertTrue(lines[0].startsWith(expected),
                "the CRLF module POM hashes as its LF spelling: " + lines[0] + " vs " + expected);
    }

    @Test
    @DisplayName("write emits the lock and its .hashes companion, LF-terminated and atomic")
    void writeEmitsTheLockAndItsHashesCompanion(@TempDir Path root) throws IOException {
        reactor(root);
        Path lock = root.resolve("modules").resolve("api").resolve("classpath-lock.txt");
        int entries = ClasspathLock.write(lock, root.resolve("m1"), List.of(
                dep("org.slf4j", "slf4j-api", "2.0.9"),
                dep("hr.test", "m2", "1.0.0")), root, ClasspathLock.Siblings.REFERENCE);
        assertEquals(2, entries);
        assertTrue(Files.isRegularFile(lock));
        String text = Files.readString(lock);
        assertEquals("m2/target/classes\norg.slf4j:slf4j-api:2.0.9\n", text,
                "sorted, LF, trailing newline");
        assertFalse(text.contains("\r"));
        Path companion = ClasspathLock.companionFor(lock);
        assertEquals(root.resolve("modules").resolve("api").resolve("classpath-lock.hashes"), companion);
        assertEquals(ClasspathLock.pomHashes(root.resolve("m1")), Files.readString(companion));
        assertFalse(Files.exists(lock.resolveSibling("classpath-lock.txt.tmp")), "the temporary is moved over, not left");
    }
}