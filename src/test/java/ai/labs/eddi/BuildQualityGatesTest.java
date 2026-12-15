/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the build's quality gates to the wiring that makes them gates.
 * <p>
 * Every rule here was, at some point, configured so it could not fail:
 * <ul>
 * <li><b>The coverage gate ran on the wrong data.</b> {@code merged-check}
 * grades {@code jacoco-merged.exec}, which is only a merge when the ITs ran —
 * but {@code skipITs} defaults to {@code true}, so a plain {@code mvn verify}
 * fed it unit-test coverage alone and failed a clean, all-green tree at 89.34%
 * against a 90/80 threshold that assumes both suites. CI never saw it: the
 * build job stops at {@code test} and the integration job passes
 * {@code -DskipITs=false}, so the breakage landed only on contributors
 * following AGENTS.md.</li>
 * <li><b>Checkstyle could not fail anything.</b> {@code failOnViolation=false}
 * plus {@code violationSeverity=warning} made {@code mvn validate} report and
 * exit 0, so the import rules AGENTS.md §4.7 calls mandatory were decorative
 * and three dead imports reached main.</li>
 * <li><b>The formatter rewrote instead of checking.</b> The {@code format} goal
 * defaults to {@code process-sources}, so every {@code compile} edited tracked
 * files — including ones the developer never touched, which then show up in
 * {@code git status} next to the real work — while CI reformatted its own
 * checkout and reported nothing, so unformatted code could merge.</li>
 * <li><b>{@code failsafe-plugin.version} was dead.</b> Failsafe read
 * {@code ${surefire-plugin.version}}, so bumping the property that exists for
 * exactly that purpose silently did nothing. The two values were equal, which
 * is what kept it invisible.</li>
 * </ul>
 * A build gate that cannot fail is indistinguishable from a passing build, so
 * none of these had a symptom until someone went looking. This test is the
 * symptom.
 */
@DisplayName("build quality gates")
class BuildQualityGatesTest {

    private static final Path POM = Path.of("pom.xml");
    private static final Path CHECKSTYLE = Path.of("checkstyle.xml");
    private static final Path CI_WORKFLOW = Path.of(".github", "workflows", "ci.yml");
    /**
     * Classes, relative to {@code ai/labs/eddi}, that only the {@code @QuarkusTest}
     * application covers and only quarkus-jacoco can credit; the Coverage Gate
     * requires each to be covered in the integration-only report (see
     * {@code ci.yml}).
     */
    private static final List<String> QUARKUS_TEST_CANARIES = List.of("engine/internal/RestAgentEngine",
            "engine/internal/ConversationService", "configs/agents/rest/RestAgentStore");
    private static final Path AGENTS_MD = Path.of("AGENTS.md");
    private static final Path BASE_IMAGE_WORKFLOW = Path.of(".github", "workflows", "base-image-check.yml");
    private static final Path WORKFLOWS = Path.of(".github", "workflows");
    private static final Path DEPENDABOT = Path.of(".github", "dependabot.yml");
    /**
     * ci.yml is read with its line endings normalised, so the job helpers split on
     * this.
     */
    private static final String LINE_FEED = "\n";
    private static final Path PRE_PUSH_HOOK = Path.of(".githooks", "pre-push");

    /**
     * The one Dockerfile base-image-check.yml is responsible for keeping current.
     */
    private static final String PRODUCTION_DOCKERFILE_DIRECTORY = "/src/main/docker";

    /**
     * An {@code import com.fasterxml.jackson.dataformat.<module>.…} line. The
     * captured segment is the Jackson data-format module name, which is also the
     * artifactId suffix: {@code yaml} is shipped by
     * {@code jackson-dataformat-yaml}.
     */
    private static final Pattern JACKSON_DATAFORMAT_IMPORT = Pattern.compile("import\\s+com\\.fasterxml\\.jackson\\.dataformat\\.([a-z0-9]+)\\.");

    /**
     * A redirection into one of the runner-supplied environment files that does not
     * quote the path — {@code >> $GITHUB_STEP_SUMMARY} rather than
     * {@code >> "$GITHUB_STEP_SUMMARY"}. The quoted form cannot match: the
     * {@code $} is preceded by a double quote there, not by the redirection
     * operator and optional whitespace this looks for.
     */
    private static final Pattern UNQUOTED_GITHUB_FILE_REDIRECTION = Pattern.compile(">>?\\s*\\$GITHUB_(?:STEP_SUMMARY|OUTPUT|ENV|PATH)\\b");

    /**
     * The {@code RELEASE_TAG_PATTERN='…'} assignment in {@code ci.yml}, capturing
     * the allowlist itself so the test can compile it and run tags through it
     * rather than comparing it to a literal. Single-quoted in the workflow so bash
     * hands the regex to {@code [[ =~ ]]} unexpanded.
     */
    private static final Pattern RELEASE_TAG_PATTERN_ASSIGNMENT = Pattern.compile("RELEASE_TAG_PATTERN='([^']+)'");

    /**
     * A {@code ${{ … }}} expression naming the {@code primary-tag} job/step output,
     * from either {@code steps.meta} or {@code needs.docker}. Harmless in an action
     * input or in markdown; command injection inside a {@code run:} block.
     */
    private static final Pattern PRIMARY_TAG_INTERPOLATION = Pattern.compile("\\$\\{\\{[^{}]*primary-tag[^{}]*\\}\\}");

    /**
     * A line opening a {@code run:} step key, with group 1 anchored at the
     * {@code run} token so its column can be read off. Matches both {@code run: |}
     * and the {@code - run: …} list-item form, and does not match a {@code run:}
     * appearing inside a script body (which is indented past its own key and never
     * starts a line at the key's column).
     */
    private static final Pattern RUN_STEP_KEY = Pattern.compile("^\\s*(?:- )?(run):(?:\\s|$)");

    /**
     * The flag that decides whether the coverage gate runs at all. Since the gate
     * carries {@code <skip>${skipITs}</skip>} it is inert in every build that does
     * not pass this, so a CI job has to.
     */
    private static final String SKIP_ITS_DISABLED = "-DskipITs=false";

    /**
     * The version {@code swagger-annotations} is managed at in pom.xml. The unused
     * <em>direct</em> dependency was removed, but swagger-parser pulls the same
     * artifact transitively at 2.2.52, so dropping the management as well would
     * downgrade the jar that actually lands in the image and the SBOM. Move this
     * with the pom when bumping it.
     */
    private static final String SWAGGER_ANNOTATIONS_VERSION = "2.2.55";

    /**
     * Files git must record as mode {@code 100755}. {@code mvnw} is invoked
     * directly by six CI jobs, and git runs a hook <em>only</em> if it is
     * executable — a 0644 {@code .githooks/pre-push} is skipped with a hint that is
     * easy to miss, which silently disarms the force-push guard AGENTS.md tells
     * contributors to activate.
     */
    private static final List<String> MUST_BE_EXECUTABLE = List.of("mvnw", ".githooks/pre-push");

    /** The property failsafe reads to decide whether the ITs run at all. */
    private static final String SKIP_ITS = "${skipITs}";

    /**
     * A test opening a document that sits at the repository root, written as a
     * single-segment {@code Path.of} literal ending in {@code .md}. Separators are
     * excluded from the character class on purpose, so a multi-segment read (a file
     * under {@code docs/}) does not match: a docs-only PR deliberately skips the
     * build, and widening that is a policy decision rather than a filter oversight.
     */
    private static final Pattern ROOT_DOCUMENT_READ = Pattern.compile("Path\\.of\\(\"([^\"/\\\\]+\\.md)\"\\)");

    /**
     * The JaCoCo executions that consume or produce integration-test coverage. Each
     * has to be skipped when the ITs are, or it grades (or merges) data that was
     * never produced.
     */
    private static final List<String> IT_COVERAGE_EXECUTIONS = List.of(
            "merge-it", "report-integration", "merge", "merged-report", "merged-check");

    /**
     * The two langchain4j release lines. Fifteen artifacts pin one of these, and a
     * bump has to move both together: a split leaves modules resolving different
     * {@code langchain4j-core} versions, which surfaces as a runtime
     * {@code NoSuchMethodError} rather than a build failure. There used to be four
     * properties for these two values.
     */
    private static final List<String> LANGCHAIN4J_VERSION_PROPERTIES = List.of(
            "${langchain4j.version}", "${langchain4j-beta.version}");

    /**
     * The one sanctioned exception to the two release lines: an artifact
     * langchain4j publishes on its own schedule, which can trail the beta line it
     * belongs to. It may use its own property, but only a patch-level lag is
     * allowed (see
     * {@link #laggingLangchain4jArtifactsStayOnTheReleaseLineAndExpire()}), and the
     * exception fails the build as soon as the property catches up with the beta
     * line, so it cannot outlive its reason. Dependabot's langchain4j group bumps
     * the property when a newer release appears.
     * <p>
     * Currently empty: {@code langchain4j-community-oci-genai} caught up with the
     * beta line at 1.22.0-beta32. Add an entry (artifactId to its own property)
     * when an artifact trails again.
     */
    private static final Map<String, String> LANGCHAIN4J_LAGGING_ARTIFACTS = Map.of();

    /**
     * checkstyle.xml carries a DOCTYPE pointing at puppycrawl.com, so the doctype
     * cannot simply be disallowed — but this test must never reach the network (it
     * would make a build gate depend on a third-party host being up). External DTDs
     * and entities are switched off and any that survive resolve to nothing.
     */
    private static Document parse(Path path) throws IOException, ParserConfigurationException, SAXException {
        assertTrue(Files.isRegularFile(path),
                "expected the working directory to be the project root; " + path.toAbsolutePath() + " not found");
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        DocumentBuilder builder = factory.newDocumentBuilder();
        builder.setEntityResolver((publicId, systemId) -> new InputSource(new StringReader("")));
        return builder.parse(path.toFile());
    }

    /** Reads a build file as text, asserting the working directory first. */
    private static String read(Path path) throws IOException {
        assertTrue(Files.isRegularFile(path),
                "expected the working directory to be the project root; " + path.toAbsolutePath() + " not found");
        return Files.readString(path, StandardCharsets.UTF_8);
    }

    /** Direct children of {@code parent} with the given tag name. */
    private static List<Element> children(Element parent, String tagName) {
        List<Element> found = new ArrayList<>();
        NodeList nodes = parent.getChildNodes();
        for (int i = 0; i < nodes.getLength(); i++) {
            Node node = nodes.item(i);
            if (node instanceof Element element && element.getTagName().equals(tagName)) {
                found.add(element);
            }
        }
        return found;
    }

    private static Optional<Element> child(Element parent, String tagName) {
        return children(parent, tagName).stream().findFirst();
    }

    /** The text of a direct child element, or {@code null} if it is absent. */
    private static String childText(Element parent, String tagName) {
        return child(parent, tagName).map(Element::getTextContent).map(String::trim).orElse(null);
    }

    /** A plugin declared in {@code /project/build/plugins}. */
    private static Element buildPlugin(Document pom, String artifactId) {
        Element build = child(pom.getDocumentElement(), "build")
                .orElseThrow(() -> new AssertionError("no <build> in pom.xml"));
        Element plugins = child(build, "plugins")
                .orElseThrow(() -> new AssertionError("no <build><plugins> in pom.xml"));
        return children(plugins, "plugin").stream()
                .filter(plugin -> artifactId.equals(childText(plugin, "artifactId")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no <plugin> with artifactId " + artifactId + " in <build><plugins>"));
    }

    private static Element execution(Element plugin, String id) {
        Element executions = child(plugin, "executions")
                .orElseThrow(() -> new AssertionError("no <executions> in " + childText(plugin, "artifactId")));
        return children(executions, "execution").stream()
                .filter(execution -> id.equals(childText(execution, "id")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no <execution> with id '" + id + "' in " + childText(plugin, "artifactId")));
    }

    /**
     * build-ci-01. The gate's own data file only exists as a merge when the ITs
     * ran, so the gate has to be skipped in exactly the runs that skip them.
     */
    @Test
    @DisplayName("the coverage gate is skipped together with the integration tests it grades")
    void coverageGateIsSkippedWithTheIntegrationTests() throws Exception {
        Element jacoco = buildPlugin(parse(POM), "jacoco-maven-plugin");

        for (String id : IT_COVERAGE_EXECUTIONS) {
            Element configuration = child(execution(jacoco, id), "configuration")
                    .orElseThrow(() -> new AssertionError("execution '" + id + "' has no <configuration>"));

            assertEquals(SKIP_ITS, childText(configuration, "skip"),
                    "jacoco execution '" + id + "' must carry <skip>" + SKIP_ITS + "</skip>. Without it, `mvn verify`"
                            + " (which defaults to skipITs=true) grades unit-test-only coverage against the merged"
                            + " UT+IT threshold and fails a clean tree with every test green.");
        }
    }

    /**
     * The other half of build-ci-01: skipping the gate must not become a way to
     * quietly lower it. 90/80 is the OpenSSF Gold target the CI integration job
     * still enforces.
     * <p>
     * Collected into a map and compared whole, deliberately. Walking the
     * {@code <limit>} elements and asserting inside an {@code if} on the counter
     * name grades only the limits that are still there, so deleting both blocks —
     * or renaming the counters to {@code LINE}/{@code METHOD} — leaves
     * {@code jacoco:check} with no rule to enforce and this test green: the exact
     * silently-disabled-gate shape the class exists to eliminate, one level up.
     */
    @Test
    @DisplayName("the coverage gate still demands 90% instructions and 80% branches")
    void coverageGateStillDemandsNinetyEighty() throws Exception {
        Element check = execution(buildPlugin(parse(POM), "jacoco-maven-plugin"), "merged-check");
        Element configuration = child(check, "configuration").orElseThrow();
        Element rule = child(child(configuration, "rules").orElseThrow(), "rule").orElseThrow();
        Element limits = child(rule, "limits").orElseThrow();

        assertEquals("verify", childText(check, "phase"), "the gate must run at verify");

        Map<String, String> thresholds = new TreeMap<>();
        for (Element limit : children(limits, "limit")) {
            thresholds.put(childText(limit, "counter"), childText(limit, "minimum"));
        }

        assertEquals(Map.of("INSTRUCTION", "0.90", "BRANCH", "0.80"), thresholds,
                "the merged-check rule must carry exactly the OpenSSF Gold limits. Absence fails here too: a rule"
                        + " with no <limit> (or with the counters renamed) enforces nothing while every test stays"
                        + " green, which is how a gate gets switched off without a diff that looks like switching a"
                        + " gate off.");
    }

    /**
     * build-ci-05. Both flags false made the whole ruleset advisory;
     * {@code violationSeverity=error} is what keeps that from swinging the other
     * way and making {@code FileLength}/{@code LineLength} blocking too.
     */
    @Test
    @DisplayName("Checkstyle can fail the build, on the error-severity rules only")
    void checkstyleCanFailTheBuild() throws Exception {
        Element checkstyle = buildPlugin(parse(POM), "maven-checkstyle-plugin");
        Element configuration = child(checkstyle, "configuration").orElseThrow();

        assertEquals("true", childText(configuration, "failOnViolation"),
                "failOnViolation=false makes `mvn validate` report violations and exit 0, so the import rules"
                        + " AGENTS.md 4.7 calls mandatory cannot block anything");
        assertEquals("error", childText(configuration, "violationSeverity"),
                "violationSeverity decides WHICH checkstyle.xml modules can fail; 'error' limits it to the ones"
                        + " marked severity=\"error\" and keeps FileLength/LineLength advisory");

        Element validate = execution(checkstyle, "validate");
        assertEquals("validate", childText(validate, "phase"));
        assertEquals(List.of("check"),
                children(child(validate, "goals").orElseThrow(), "goal").stream().map(Element::getTextContent).map(String::trim).toList());
    }

    /**
     * build-ci-06. {@code format} defaults to {@code process-sources}, so binding
     * it means every build mutates tracked sources instead of checking them.
     */
    @Test
    @DisplayName("the formatter checks sources rather than rewriting them")
    void formatterChecksRatherThanRewrites() throws Exception {
        Element formatter = buildPlugin(parse(POM), "formatter-maven-plugin");
        List<String> goals = new ArrayList<>();
        for (Element execution : children(child(formatter, "executions").orElseThrow(), "execution")) {
            children(child(execution, "goals").orElseThrow(), "goal")
                    .forEach(goal -> goals.add(goal.getTextContent().trim()));
        }

        assertTrue(goals.contains("validate"),
                "the formatter must run its validate goal so unformatted sources FAIL the build");
        assertFalse(goals.contains("format"),
                "the format goal rewrites tracked files on every compile/test/package — including files the developer"
                        + " never touched, which then land in `git status` next to the real work (AGENTS.md rule 5)."
                        + " `./mvnw formatter:format` stays the explicit developer command.");
    }

    /**
     * build-ci-11. Failsafe read {@code ${surefire-plugin.version}}, so the
     * property named for it was dead and a bump to it changed nothing. The two
     * values were identical, which is precisely what hid the bug.
     */
    @Test
    @DisplayName("failsafe is pinned by its own version property")
    void failsafeUsesItsOwnVersionProperty() throws Exception {
        assertEquals("${failsafe-plugin.version}", childText(buildPlugin(parse(POM), "maven-failsafe-plugin"), "version"),
                "failsafe pinned to ${surefire-plugin.version} means bumping failsafe-plugin.version does nothing,"
                        + " silently, until the two values diverge");
    }

    /**
     * build-ci-12 (the property half). Fifteen artifacts, two release lines, and
     * previously four properties — two pairs holding identical strings, so the
     * natural half-finished bump left modules on different {@code langchain4j-core}
     * versions.
     * <p>
     * A missing {@code <version>} is an offender too, and it used to be the one
     * shape that slipped through: skipping the check when the element is absent
     * lets an artifact fall back to whatever a BOM or another dependency's
     * transitive tree supplies, which is precisely the "not pinned to one of these
     * two coordinated properties" state this test claims to forbid — arrived at
     * without a value for anyone to notice.
     */
    @Test
    @DisplayName("every langchain4j artifact pins one of the two version properties")
    void langchain4jArtifactsUseOneOfTwoProperties() throws Exception {
        Document pom = parse(POM);
        Element dependencies = child(pom.getDocumentElement(), "dependencies").orElseThrow();
        List<String> offenders = new ArrayList<>();

        for (Element dependency : children(dependencies, "dependency")) {
            if (!"dev.langchain4j".equals(childText(dependency, "groupId"))) {
                continue;
            }
            String artifactId = childText(dependency, "artifactId");
            String version = childText(dependency, "version");
            if (version == null) {
                offenders.add(artifactId + " -> no <version>");
            } else if (!LANGCHAIN4J_VERSION_PROPERTIES.contains(version)
                    && !version.equals(LANGCHAIN4J_LAGGING_ARTIFACTS.get(artifactId))) {
                offenders.add(artifactId + " -> " + version);
            }
        }

        assertEquals(List.of(), offenders,
                "langchain4j artifacts must pin " + LANGCHAIN4J_VERSION_PROPERTIES + " and nothing else — a third"
                        + " property is a value that can drift out of step, and the mismatch surfaces as a runtime"
                        + " NoSuchMethodError rather than a build failure. An artifact with no <version> at all is"
                        + " the same failure with nothing to read: it resolves through a BOM or a transitive tree,"
                        + " so the two release lines can part company without either property changing.");
    }

    /**
     * The exception in {@link #LANGCHAIN4J_LAGGING_ARTIFACTS} is bounded twice. The
     * lagging artifact must stay on the same major.minor line as the core, so only
     * a patch-level difference, the kind langchain4j keeps binary compatible, is
     * ever tolerated. And the exception expires: once its property equals the beta
     * property, the artifact must rejoin the beta line and the entry must go, or
     * this test fails.
     */
    @Test
    @DisplayName("a lagging langchain4j artifact trails only by a patch, and its exception expires")
    void laggingLangchain4jArtifactsStayOnTheReleaseLineAndExpire() throws Exception {
        Element properties = child(parse(POM).getDocumentElement(), "properties").orElseThrow();
        String core = childText(properties, "langchain4j.version");
        String beta = childText(properties, "langchain4j-beta.version");
        String coreLine = core.substring(0, core.lastIndexOf('.'));

        for (Map.Entry<String, String> lagging : LANGCHAIN4J_LAGGING_ARTIFACTS.entrySet()) {
            String property = lagging.getValue().substring(2, lagging.getValue().length() - 1);
            String version = childText(properties, property);
            assertNotNull(version, "<" + property + "> is not defined in pom.xml, but " + lagging.getKey()
                    + " is listed as lagging behind it");
            assertNotEquals(beta, version, lagging.getKey() + " has caught up with the beta line (" + beta
                    + "): pin it to ${langchain4j-beta.version} again and remove its LANGCHAIN4J_LAGGING_ARTIFACTS"
                    + " entry and the <" + property + "> property");
            assertTrue(version.startsWith(coreLine + "."), lagging.getKey() + " is on " + version + " while the"
                    + " core is on " + core + ": only a patch-level lag on the same " + coreLine + " line is"
                    + " tolerated, since that is what langchain4j keeps binary compatible");
        }
    }

    /**
     * build-ci-05, checkstyle.xml half. {@code violationSeverity=error} in the pom
     * only blocks on modules that declare that severity; without these the gate
     * exists but grades nothing.
     */
    @Test
    @DisplayName("the import rules carry the error severity the gate blocks on")
    void importRulesAreErrorSeverity() throws Exception {
        Document checkstyle = parse(CHECKSTYLE);
        NodeList modules = checkstyle.getElementsByTagName("module");

        for (String name : List.of("UnusedImports", "RedundantImport")) {
            Element module = null;
            for (int i = 0; i < modules.getLength(); i++) {
                Element candidate = (Element) modules.item(i);
                if (name.equals(candidate.getAttribute("name"))) {
                    module = candidate;
                    break;
                }
            }
            assertNotNull(module, "checkstyle.xml declares no " + name + " module");

            String severity = children(module, "property").stream()
                    .filter(property -> "severity".equals(property.getAttribute("name")))
                    .map(property -> property.getAttribute("value"))
                    .findFirst()
                    .orElse(null);
            assertEquals("error", severity,
                    name + " must be severity=\"error\": the pom blocks at violationSeverity=error, so a module left"
                            + " at the Checker's default \"warning\" is reported and ignored");
        }
    }

    /**
     * build-ci-20. The upstream default alternation is {@code a href|href}; this
     * copy had {@code a]href}, and {@code ]} outside a character class is a
     * literal, so the alternative matched text that appears in no Java file.
     * Harmless while Checkstyle could not fail, noise the moment it can.
     */
    @Test
    @DisplayName("the LineLength ignorePattern exempts anchors as intended")
    void lineLengthIgnorePatternIsNotTypoed() throws Exception {
        Document checkstyle = parse(CHECKSTYLE);
        NodeList modules = checkstyle.getElementsByTagName("module");
        String ignorePattern = null;

        for (int i = 0; i < modules.getLength(); i++) {
            Element module = (Element) modules.item(i);
            if ("LineLength".equals(module.getAttribute("name"))) {
                ignorePattern = children(module, "property").stream()
                        .filter(property -> "ignorePattern".equals(property.getAttribute("name")))
                        .map(property -> property.getAttribute("value"))
                        .findFirst()
                        .orElse(null);
            }
        }

        assertNotNull(ignorePattern, "checkstyle.xml declares no LineLength ignorePattern");
        assertFalse(ignorePattern.contains("a]href"),
                "'a]href' is a typo of the upstream 'a href'; ']' outside a character class is a literal, so the"
                        + " alternative matches nothing and Javadoc anchors are reported as violations");
        assertTrue(ignorePattern.contains("a href"), "the upstream alternation exempts HTML anchors in Javadoc");
    }

    /**
     * The other half of build-ci-05, corrected. This assertion used to demand
     * {@code failsOnError=true} on the premise that it covers Checkstyle
     * <em>processing</em> errors — an unparseable source, a rule that throws on a
     * new language construct — which {@code failOnViolation} would not reach. The
     * plugin's own descriptor (maven-checkstyle-plugin 3.6.0,
     * {@code META-INF/maven/plugin.xml}, the authoritative source AGENTS.md rule 7
     * points at) says the opposite: <em>"If this is true, and Checkstyle reported
     * any violations or errors, the build fails immediately after running
     * Checkstyle, before checking the log for logViolationsToConsole. If you want
     * to use logViolationsToConsole, use failOnViolation instead of this."</em>
     * <p>
     * So it is a second gate over the same error-severity set — the executor counts
     * ERROR-severity events and throws before the mojo's own violation summary runs
     * — reached earlier and reported worse, on a build that sets
     * {@code consoleOutput}. Genuine processing errors need no flag at all:
     * Checkstyle's {@code Checker.haltOnException} defaults to true, so an
     * unparseable source aborts the run regardless.
     * <p>
     * The flag is therefore not configured, and this test exists so it cannot come
     * back carrying the justification that was just disproved.
     */
    @Test
    @DisplayName("Checkstyle blocks through failOnViolation, not through failsOnError")
    void checkstyleBlocksThroughFailOnViolation() throws Exception {
        Element configuration = child(buildPlugin(parse(POM), "maven-checkstyle-plugin"), "configuration").orElseThrow();

        assertNull(childText(configuration, "failsOnError"),
                "failsOnError buys nothing here: per the plugin's own descriptor it fails on the same violations"
                        + " failOnViolation+violationSeverity already block, only earlier and with the worse"
                        + " \"Failed during checkstyle execution\" message, and it is explicitly documented as the"
                        + " wrong choice when violations are logged to the console. It is NOT a processing-error"
                        + " guard — Checker.haltOnException already is one. Leave it unset.");
    }

    /**
     * U10. The blocking import rules grade {@code src/main/java} only —
     * {@code includeTestSourceDirectory} defaults to false — while
     * {@code formatter:validate} grades both source roots. AGENTS.md §4.7 has to
     * say which is which, because a contributor who reads "any compile, test or
     * verify will stop on either" and finds an unused test import merging anyway
     * concludes the gate is broken rather than narrower than advertised.
     * <p>
     * The flag is written out explicitly rather than left to its default so that
     * this assertion has something to read, and so that turning it on is a visible
     * edit. Flip it and this test fails until the sentence in AGENTS.md is updated
     * too — which is the point: the two must move together.
     */
    @Test
    @DisplayName("the Checkstyle import gate's scope is stated in the pom and matches AGENTS.md")
    void checkstyleImportGateScopeMatchesTheDocs() throws Exception {
        Element configuration = child(buildPlugin(parse(POM), "maven-checkstyle-plugin"), "configuration").orElseThrow();
        String includeTests = childText(configuration, "includeTestSourceDirectory");
        String agents = read(AGENTS_MD);

        assertNotNull(includeTests,
                "state includeTestSourceDirectory explicitly — the default is false, and a scope nobody wrote down"
                        + " is a scope nobody can check against the documentation");

        if ("true".equals(includeTests)) {
            assertFalse(agents.contains("`src/main/java` only"),
                    "Checkstyle now grades test sources too, so AGENTS.md §4.7 must stop scoping the import gate to"
                            + " src/main/java");
        } else {
            assertEquals("false", includeTests, "includeTestSourceDirectory must be true or false");
            assertTrue(agents.contains("`src/main/java` only"),
                    "the Checkstyle import gate does NOT grade src/test/java, so AGENTS.md §4.7 must say so — the"
                            + " unqualified promise that any compile/test/verify stops on an unused import is true"
                            + " for formatter:validate (both roots) and false for Checkstyle");
        }
    }

    /**
     * U5. Making the coverage gate conditional on {@code skipITs} fixed a build
     * that failed on a clean tree, but it moved the enforcement out of the pom and
     * into a single CI command line. Delete or typo {@code -DskipITs=false} there
     * and the OpenSSF Gold 90/80 threshold is off everywhere, with every test still
     * green and nothing to see — which is the invisible-disabled-gate shape the
     * rest of this class exists to eliminate, reintroduced one layer up.
     * <p>
     * Since the gate moved out of Integration Tests into its own job, the line to
     * pin is the explicit {@code jacoco:check@merged-check} invocation there. The
     * integration-test job still runs {@code verify -DskipITs=false}, but with
     * {@code -Djacoco.haltOnFailure=false} (it has no unit-test data), so a search
     * for that pair alone — what this test used to do — would stay green with the
     * gate disarmed. What is graded: exactly one invocation of the check, armed and
     * not relaxed, in a job that waits for both suites, refuses to run on missing
     * data, and that docker cannot publish without. And, as a second pin, the
     * integration job's own {@code verify} still passes {@code -DskipITs=false}:
     * without it that job runs no integration test and produces no IT data.
     */
    @Test
    @DisplayName("the merged coverage gate is armed in CI, fed by both suites, and blocks publishing")
    void theCoverageGateIsArmedByCi() throws Exception {
        // Only executable `run:` content counts. A comment that still names the goal
        // (`# ./mvnw … jacoco:check@merged-check -DskipITs=false`) or a step name does
        // not run it, and the merged report alone still writes jacoco.csv, so a raw
        // text search would stay green with the check commented out.
        Map<String, List<String>> invocations = executableRunLines(read(CI_WORKFLOW), "jacoco:check@merged-check");
        List<String> checks = invocations.values().stream().flatMap(List::stream).toList();
        assertEquals(1, checks.size(), CI_WORKFLOW + " must invoke jacoco:check@merged-check exactly once, in"
                + " executable run: content — that invocation is the 90/80 gate. Found: " + invocations);
        String gateJob = invocations.keySet().iterator().next();
        assertEquals("coverage-gate", gateJob, "the merged-check invocation must run in coverage-gate");
        String check = checks.get(0);
        assertTrue(check.startsWith("./mvnw "),
                "the merged-check goal must be an argument of ./mvnw in command position, not text an echo or"
                        + " another command merely prints: " + check);
        assertTrue(check.contains(SKIP_ITS_DISABLED),
                "the merged-check invocation must pass " + SKIP_ITS_DISABLED + ": the execution carries"
                        + " <skip>${skipITs}</skip>, so without it the gate skips itself. Found: " + check);
        assertFalse(check.replace(" ", "").matches(".*\\|\\|(true|:).*"),
                "the merged-check invocation must not swallow its own exit code with `|| true`/`|| :`: " + check);
        for (String relaxation : List.of("haltOnFailure", "jacoco.skip", "skipTests")) {
            assertFalse(check.contains(relaxation),
                    "the merged-check invocation must not pass " + relaxation + ", which turns the gate into a"
                            + " report: " + check);
        }

        Map<String, String> jobs = ciJobBlocks();
        List<String> gateNeeds = ciJobNeeds(jobs.get(gateJob));
        assertTrue(gateNeeds.containsAll(List.of("build-and-test", "integration-test")),
                gateJob + " must need build-and-test and integration-test, whose execution data it merges: "
                        + gateNeeds);
        String gateBlock = jobs.get(gateJob);
        assertFalse(gateBlock.contains("continue-on-error"),
                gateJob + " must not use continue-on-error: it turns a failed coverage check into a green job");
        // jacoco-quarkus.exec is not on this list: since Quarkus 4 the quarkus-jacoco
        // probes are recorded into jacoco-it.exec (same JaCoCo runtime as the failsafe
        // agent), so the separate file is no longer written. What replaces requiring it
        // is the canary check below.
        for (String data : List.of("target/jacoco.exec", "target/jacoco-it.exec")) {
            assertTrue(gateBlock.contains(data),
                    gateJob + " must check that " + data + " is present before merging: JaCoCo skips a missing"
                            + " file with an info line, so the gate would grade less data, or none, and pass");
        }
        assertTrue(gateBlock.contains("[ ! -s \"$f\" ]") && gateBlock.contains("target/site/jacoco-merged/jacoco.csv"),
                gateJob + " must fail on an empty or missing data file and on a missing merged report");

        // Presence of jacoco-it.exec does not show that the @QuarkusTest probes are in
        // it; without them the IT data covers about a third fewer classes and the
        // merged gate can still pass. So the gate grades the integration-only report
        // for classes only quarkus-jacoco can credit, and each canary must exist.
        assertTrue(gateBlock.contains("- name: The integration data holds the @QuarkusTest-only classes")
                && gateBlock.contains("csv=target/site/jacoco-it/jacoco.csv"),
                gateJob + " must check the integration-only report (target/site/jacoco-it/jacoco.csv) for the"
                        + " @QuarkusTest-only canary classes: without it, losing the quarkus-jacoco data stays green");
        for (String canary : QUARKUS_TEST_CANARIES) {
            assertTrue(gateBlock.contains("ai.labs.eddi." + canary.replace('/', '.').replaceFirst("\\.([^.]+)$", ",$1")),
                    gateJob + " must require IT coverage of the @QuarkusTest-only canary " + canary);
            assertTrue(Files.isRegularFile(Path.of("src", "main", "java", "ai", "labs", "eddi", canary + ".java")),
                    "the coverage canary " + canary + " no longer exists under src/main/java: pick another class"
                            + " that only the @QuarkusTest application covers and update ci.yml with it");
        }
        assertTrue(ciJobNeeds(jobs.get("docker")).contains(gateJob),
                "docker must need " + gateJob + ", or an image below the coverage threshold is still published");

        // The integration job is what produces jacoco-it.exec and runs the
        // Testcontainers suite at all: skipITs defaults to true, so without
        // -DskipITs=false its verify runs no integration test, the coverage gate
        // above would grade unit-test data only, and docker would publish untested.
        String integrationJob = jobs.get("integration-test");
        assertFalse(integrationJob.contains("continue-on-error"),
                "integration-test must not use continue-on-error: it turns failing integration tests into a green job");
        List<String> integrationVerify = integrationJob.lines()
                .map(String::trim)
                .filter(line -> !line.startsWith("#"))
                .filter(line -> line.contains("mvnw verify"))
                .toList();
        assertEquals(1, integrationVerify.size(),
                "integration-test must run exactly one `mvnw verify`. Found: " + integrationVerify);
        String verify = integrationVerify.get(0);
        assertTrue(verify.contains(SKIP_ITS_DISABLED),
                "integration-test's `mvnw verify` must pass " + SKIP_ITS_DISABLED + ", or it runs no integration test"
                        + " (skipITs defaults to true). Found: " + verify);
        assertFalse(verify.replace(" ", "").matches(".*\\|\\|(true|:).*") || verify.contains("-DskipTests"),
                "integration-test's `mvnw verify` must not swallow its exit code or pass -DskipTests: " + verify);
    }

    /**
     * The regression case for {@link #executableRunLines}: the goal named only in a
     * shell comment, a YAML comment or a step name is not an invocation, so the
     * coverage-gate test above cannot be satisfied by a commented-out check.
     */
    @Test
    @DisplayName("a merged-check goal that appears only in a comment is not counted as an invocation")
    void aCommentedOutCoverageCheckIsNotAnInvocation() throws Exception {
        String commentedOut = String.join(LINE_FEED,
                "jobs:",
                "  coverage-gate:",
                "    steps:",
                "      # ./mvnw jacoco:check@merged-check -DskipITs=false",
                "      - name: Merge coverage and enforce the 90/80 gate (jacoco:check@merged-check)",
                "        run: |",
                "          # ./mvnw compile jacoco:check@merged-check -DskipITs=false -B",
                "            # jacoco:check@merged-check",
                "          ./mvnw compile # jacoco:check@merged-check -DskipITs=false",
                "          ./mvnw compile jacoco:merge@merge jacoco:report@merged-report -DskipITs=false -B",
                "");
        assertEquals(Map.of(), executableRunLines(commentedOut, "jacoco:check@merged-check"),
                "a goal named only in comments or a step name must not count as an invocation");

        String armed = commentedOut.replace(
                "jacoco:report@merged-report -DskipITs=false -B",
                "jacoco:report@merged-report \\" + LINE_FEED + "            jacoco:check@merged-check -DskipITs=false -B");
        assertEquals(
                Map.of("coverage-gate", List.of("./mvnw compile jacoco:merge@merge jacoco:report@merged-report"
                        + " jacoco:check@merged-check -DskipITs=false -B")),
                executableRunLines(armed, "jacoco:check@merged-check"),
                "a real invocation, backslash continuation included, must still be found as one command line");
    }

    /**
     * Every command line of every job's {@code run:} steps that contains
     * {@code needle}, keyed by job id. Only executable shell content is read: the
     * workflow is parsed as YAML, so step names, keys and YAML comments are never
     * seen; backslash continuations are joined into one command line; and lines
     * that are shell comments, whole-line or trailing, are dropped.
     */
    private static Map<String, List<String>> executableRunLines(String workflow, String needle) throws IOException {
        Map<String, List<String>> found = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> job : new YAMLMapper().readTree(workflow).path("jobs").properties()) {
            for (JsonNode step : job.getValue().path("steps")) {
                JsonNode run = step.get("run");
                if (run == null || !run.isTextual()) {
                    continue;
                }
                String joined = run.asText().replaceAll("[ \\t]*\\\\[ \\t]*\\r?\\n[ \\t]*", " ");
                joined.lines()
                        .map(String::strip)
                        .filter(line -> !line.startsWith("#"))
                        // A trailing comment: `#` after whitespace starts one in the shell.
                        .map(line -> line.replaceFirst("\\s+#.*$", ""))
                        .filter(line -> !line.isEmpty())
                        .filter(line -> line.contains(needle))
                        .forEach(line -> found.computeIfAbsent(job.getKey(), key -> new ArrayList<>()).add(line));
            }
        }
        return found;
    }

    /**
     * Trivy Filesystem Scan reads the checkout, not the packages in the image, and
     * the scan step in docker runs on push events only — so a fixable HIGH or
     * CRITICAL CVE in the image used to pass every pull request and the merge queue
     * and fail only on main, after the merge. trivy-image scans the image
     * build-image produced on every change that builds one, blocking, and both
     * docker and CI Gate need it; CI Gate also requires it to have run whenever the
     * code changed, because a skipped need otherwise counts as passed.
     */
    @Test
    @DisplayName("the built image is CVE-scanned, blocking, before a merge and not only before publishing")
    void theBuiltImageIsScannedBeforeMerge() throws Exception {
        JsonNode workflowJobs = new YAMLMapper().readTree(read(CI_WORKFLOW)).path("jobs");
        JsonNode scanJob = workflowJobs.path("trivy-image");
        assertTrue(scanJob.isObject(), CI_WORKFLOW + " must declare the trivy-image job");
        assertFalse(scanJob.has("continue-on-error"),
                "trivy-image must not use continue-on-error: it turns a CVE finding into a green job");
        String condition = scanJob.path("if").asText();
        assertFalse(condition.contains("event_name") || condition.contains("github.ref"),
                "trivy-image must run on pull requests and in the merge queue, not only on pushes: " + condition);

        List<JsonNode> scans = new ArrayList<>();
        scanJob.path("steps").forEach(step -> {
            if (step.path("uses").asText().startsWith("aquasecurity/trivy-action@")) {
                scans.add(step);
            }
        });
        assertEquals(1, scans.size(), "trivy-image must run exactly one Trivy step");
        JsonNode scan = scans.get(0);
        JsonNode with = scan.path("with");
        assertFalse(scan.has("continue-on-error"), "the Trivy step must not use continue-on-error");
        assertEquals("image", with.path("scan-type").asText(), "trivy-image must scan the image, not the checkout");
        assertTrue(with.path("image-ref").asText().endsWith(":ci"),
                "trivy-image must scan the image build-image produced (tagged :ci): " + with.path("image-ref"));
        assertEquals("1", with.path("exit-code").asText(), "a finding must fail trivy-image (exit-code 1)");
        assertEquals("CRITICAL,HIGH", with.path("severity").asText(),
                "trivy-image must grade the same severities as the publish-time scan");

        Map<String, String> jobs = ciJobBlocks();
        assertTrue(ciJobNeeds(jobs.get("trivy-image")).contains("build-image"),
                "trivy-image must need build-image, whose artifact it scans");
        assertTrue(ciJobNeeds(jobs.get("docker")).contains("trivy-image"),
                "docker must need trivy-image, and so (by the CI Gate test) must ci-gate");
        List<String> requiredWithCode = jobs.get("ci-gate").lines()
                .map(String::strip)
                .filter(line -> line.startsWith("for job in ") && line.endsWith("do require \"$job\" \"$CODE\"; done"))
                .toList();
        assertEquals(1, requiredWithCode.size(), "ci-gate must have one loop of jobs required when the code changed");
        assertTrue(List.of(requiredWithCode.get(0).split(" ")).contains("trivy-image"),
                "ci-gate must require trivy-image to succeed when the code changed, or a skipped scan passes: "
                        + requiredWithCode.get(0));
    }

    /**
     * Build &amp; Test runs surefire with {@code -Dsurefire.forkCount=3}. Declaring
     * {@code <excludes>} replaces surefire's default {@code **}{@code /*$*}
     * exclude, and without it every {@code @Nested} class whose name matches an
     * include pattern was also sent to a fork as a class of its own: those tests
     * ran twice, the console total counted them twice (41,178 against 37,823), and
     * the outer and inner runs overwrote each other's {@code TEST-*.xml}, so the
     * uploaded reports held duplicated testcases and lost 331 classes. In one JVM
     * the JUnit Platform folds the duplicate selection away, which is why it only
     * showed up once CI forked.
     */
    @Test
    @DisplayName("surefire excludes inner classes, so forked runs execute and report each @Nested test once")
    void surefireExcludesInnerClassesForForkedRuns() throws Exception {
        Element surefire = buildPlugin(parse(POM), "maven-surefire-plugin");
        Element configuration = child(surefire, "configuration").orElseThrow();
        List<String> excludes = child(configuration, "excludes")
                .map(excludesElement -> children(excludesElement, "exclude").stream()
                        .map(e -> e.getTextContent().strip())
                        .toList())
                .orElse(List.of());
        assertTrue(excludes.contains("**/*$*"),
                "surefire's <excludes> must keep **/*$*: declaring <excludes> drops surefire's default inner-class"
                        + " exclude, and with forkCount > 1 every matching @Nested class then runs a second time as a"
                        + " test class of its own, double-counting the total and corrupting the XML reports. Found: "
                        + excludes);
        assertTrue(excludes.contains("**/*IT.java"),
                "surefire must keep excluding **/*IT.java, which failsafe runs. Found: " + excludes);
    }

    /**
     * The release half of the version single-source-of-truth work. The PR preflight
     * dry-run builds the image with {@code EDDI_VERSION=$POM_VERSION} and then
     * asserts the Red Hat {@code version} label equals the pom version, while the
     * release build labels the image with the git tag
     * ({@code ${GITHUB_REF#refs/tags/}}). Nothing reconciled the two, so a hot-fix
     * tagged {@code 6.3.1} on a tree whose pom still said {@code 6.3.0} would
     * publish an image LABELLED 6.3.1 whose running application reports 6.3.0 in
     * its banner, its User-Agent, {@code /openapi} and
     * {@code quarkus.container-image.additional-tags} — and the preflight job
     * cannot see it, because on a pull request both of its values come from the
     * same pom.
     * <p>
     * The parity check lives in the one place that knows the tag, and it is release
     * -only, which means it is also the path nobody dry-runs. So it is pinned here
     * rather than trusted.
     */
    @Test
    @DisplayName("the release build refuses a git tag that disagrees with pom.xml")
    void releaseTagMustMatchThePomVersion() throws Exception {
        String ci = read(CI_WORKFLOW);

        assertTrue(ci.contains("\"$PRIMARY_TAG\" != \"$POM_VERSION\""),
                CI_WORKFLOW + " does not compare the pushed tag against the pom version. Without that comparison the"
                        + " published image's `version` label (built from the tag) and everything the application"
                        + " reports about itself (derived from pom.xml) can disagree, and the PR preflight — which"
                        + " reads the pom for both sides — passes either way.");
        assertTrue(ci.contains("::error::Tag '${PRIMARY_TAG}' does not match pom.xml version"),
                "the tag/pom mismatch must fail the docker job with a ::error:: annotation, not just log");
    }

    /**
     * CWE-78. The pom-parity check above is a <em>prefix</em> check
     * ({@code "${POM_VERSION}-"*}), so on its own it accepts {@code 6.3.0-$(id)} —
     * a perfectly legal git ref name. That tag becomes {@code PRIMARY_TAG}, a job
     * output, and then a Docker tag, a {@code --build-arg} and a cosign subject in
     * five downstream jobs, two of which hold the Docker Hub credentials and the
     * Sigstore signing identity. Pushing a tag needs write access, so this is not
     * anonymous RCE; it is the escalation from tag-push rights to arbitrary command
     * execution beside the release secrets, which is a materially larger grant than
     * "may cut a release".
     * <p>
     * This grades the allowlist <em>relationally</em> — it lifts the pattern out of
     * the workflow, compiles it, and runs tags through it — because a literal
     * assertion would pass against a pattern that had been quietly widened to
     * {@code .*}. Bash ERE and {@link Pattern} agree on the constructs used here,
     * so the regex this compiles is the regex {@code [[ =~ ]]} applies.
     */
    @Test
    @DisplayName("the release build validates the whole tag against a strict allowlist")
    void releaseTagIsValidatedAgainstAStrictAllowlist() throws Exception {
        String ci = read(CI_WORKFLOW);

        Matcher assignment = RELEASE_TAG_PATTERN_ASSIGNMENT.matcher(ci);
        assertTrue(assignment.find(),
                CI_WORKFLOW + " no longer assigns RELEASE_TAG_PATTERN='…'. The tag comes from GITHUB_REF and reaches"
                        + " a Docker tag, a --build-arg and a cosign subject, so the WHOLE tag has to clear an"
                        + " allowlist — a prefix check against the pom version accepts 6.3.0-$(id).");
        String allowlist = assignment.group(1);

        assertTrue(ci.contains("if [[ ! \"$PRIMARY_TAG\" =~ $RELEASE_TAG_PATTERN ]]; then"),
                "RELEASE_TAG_PATTERN is assigned but never applied to $PRIMARY_TAG in " + CI_WORKFLOW
                        + ". A pattern nothing matches against validates nothing. Pattern was: " + allowlist);
        assertTrue(ci.contains("::error::Tag '${PRIMARY_TAG}' is not a valid release tag"),
                "a rejected tag must fail the docker job with a ::error:: annotation naming the offending tag,"
                        + " not just log");
        assertTrue(allowlist.startsWith("^") && allowlist.endsWith("$"),
                "the allowlist must anchor BOTH ends, or it degrades to the prefix check it replaces —"
                        + " '6.3.0-$(id)' contains a matching '6.3.0'. Pattern was: " + allowlist);

        Pattern accepted = Pattern.compile(allowlist);

        // A legitimate release must still go through. Every tag this project has
        // published since 4.8.0 has this shape.
        for (String tag : List.of("6.3.0", "6.3.0-RC2", "6.0.0-RC1", "10.12.34", "6.3.0-rc.1", "6.3.0-beta-2")) {
            assertTrue(accepted.matcher(tag).matches(),
                    "the allowlist rejects the legitimate release tag '" + tag + "', which would break the release"
                            + " path it is meant to protect. Pattern was: " + allowlist);
        }

        // Every one of these is a legal git ref name, so every one of these is
        // pushable. None may reach a shell.
        List<String> mustReject = List.of(
                "6.3.0-$(id)", "6.3.0-`id`", "6.3.0;id", "6.3.0 && id", "6.3.0|id", "6.3.0\nid",
                "6.3.0'", "6.3.0\"", "6.3.0-${IFS}id", "$(id)", "6.3.0 6.3.1", "6.3.0-a>b",
                "v6.3.0", "6.3", "6.3.0-", "6.3.0.", "", "-6.3.0");
        for (String tag : mustReject) {
            assertFalse(accepted.matcher(tag).matches(),
                    "the allowlist accepts '" + tag + "'. It is a legal git ref name, so it is pushable, and"
                            + " PRIMARY_TAG is spliced into docker/cosign command lines in the jobs holding the"
                            + " registry credentials. Pattern was: " + allowlist);
        }
    }

    /**
     * An empty {@code ${{ }}} anywhere in a {@code run:} body is a workflow-level
     * syntax error, not a comment.
     * <p>
     * The runner interpolates every expression in a {@code run:} block into the
     * script text before bash sees it, and it does not know that a {@code #} makes
     * the rest of the line a shell comment — so an expression written inside one is
     * still evaluated, and an empty expression fails to parse. GitHub then rejects
     * the whole file: no job runs, the run is listed by PATH rather than by the
     * workflow's {@code name:}, and every required check simply never reports. A PR
     * in that state shows nothing failing, which is worse than a red build.
     * <p>
     * This cost a real debugging round on this branch: a comment written to explain
     * that the tag must not be interpolated contained the literal token it was
     * warning about, and disabled the entire pipeline.
     */
    @Test
    @DisplayName("no workflow interpolates an empty expression inside a run: block")
    void noRunBlockContainsAnEmptyExpression() throws Exception {
        List<Path> workflows;
        try (Stream<Path> paths = Files.list(WORKFLOWS)) {
            workflows = paths.filter(path -> path.getFileName().toString().endsWith(".yml")).sorted().toList();
        }
        assertFalse(workflows.isEmpty(),
                "found no workflow under " + WORKFLOWS.toAbsolutePath() + ", so this sweep grades nothing");

        List<String> empties = new ArrayList<>();
        for (Path workflow : workflows) {
            List<String> lines = read(workflow).lines().toList();
            int runIndent = -1;
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                boolean insideRunBody = runIndent >= 0 && (line.isBlank() || indentOf(line) > runIndent);
                if (runIndent >= 0 && !insideRunBody) {
                    runIndent = -1;
                }
                int runKey = runKeyColumn(line);
                if (runKey >= 0) {
                    runIndent = runKey;
                }
                if ((insideRunBody || runKey >= 0) && line.replace(" ", "").contains("${{}}")) {
                    empties.add(workflow + ":" + (i + 1) + "  " + line.strip());
                }
            }
        }

        assertEquals(List.of(), empties,
                "these lines sit inside a run: block and contain an empty ${{ }}. The runner evaluates every"
                        + " expression in the script text — a leading # does not exempt it — and an empty one is a"
                        + " syntax error that makes GitHub reject the whole workflow file. No job runs, the run is"
                        + " listed by path instead of by name, and the required checks never report at all, so the"
                        + " PR looks merely unfinished rather than broken. Write the token without the braces");
    }

    /**
     * The other half of the CWE-78 fix, and the half a targeted assertion cannot
     * hold: {@code ${{ }}} is substituted into the script text <em>before</em> bash
     * parses it, so one new {@code PRIMARY_TAG="${{ … }}"} line anywhere reopens
     * command injection no matter how strict the allowlist above is. Validation and
     * {@code env:} are belt and braces — neither is redundant, because the
     * allowlist protects against a crafted tag while {@code env:} protects against
     * the allowlist being widened later.
     * <p>
     * A sweep rather than a fixed list of steps, for the same reason
     * {@link #githubEnvironmentFileRedirectionsAreQuoted} is one: the failure mode
     * is a <em>new</em> site, and a list only ever covers the sites that already
     * existed. {@code needs.docker.outputs.primary-tag} in an action input or in
     * release-notes markdown is fine — this looks only inside {@code run:}.
     */
    @Test
    @DisplayName("no run: block splices the release tag into its shell source")
    void theReleaseTagNeverReachesShellSourceByInterpolation() throws Exception {
        List<Path> workflows;
        try (Stream<Path> paths = Files.list(WORKFLOWS)) {
            workflows = paths.filter(path -> path.getFileName().toString().endsWith(".yml")).sorted().toList();
        }
        assertFalse(workflows.isEmpty(),
                "found no workflow under " + WORKFLOWS.toAbsolutePath() + ", so this sweep grades nothing —"
                        + " teach it where the workflows moved rather than leaving it vacuous");

        List<String> spliced = new ArrayList<>();
        for (Path workflow : workflows) {
            List<String> lines = read(workflow).lines().toList();
            int runIndent = -1;
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                boolean insideRunBody = runIndent >= 0 && (line.isBlank() || indentOf(line) > runIndent);
                if (runIndent >= 0 && !insideRunBody) {
                    runIndent = -1;
                }
                int runKey = runKeyColumn(line);
                if (runKey >= 0) {
                    runIndent = runKey;
                }
                if ((insideRunBody || runKey >= 0) && PRIMARY_TAG_INTERPOLATION.matcher(line).find()) {
                    spliced.add(workflow + ":" + (i + 1) + "  " + line.strip());
                }
            }
        }

        assertEquals(List.of(), spliced,
                "these run: blocks interpolate the release tag with ${{ }}. The runner substitutes that into the"
                        + " script text BEFORE bash parses it, so a tag such as 6.3.0-$(id) executes on the runner —"
                        + " quoting it inside the script cannot help. Bind it with `env:  PRIMARY_TAG: ${{ … }}` and"
                        + " reference \"$PRIMARY_TAG\" in the script instead");
    }

    /** Number of leading space characters on {@code line}. */
    private static int indentOf(String line) {
        int i = 0;
        while (i < line.length() && line.charAt(i) == ' ') {
            i++;
        }
        return i;
    }

    /**
     * The column at which a line opens a {@code run:} step key, or {@code -1} if it
     * does not. {@code - run: |} puts the key two columns right of the list dash,
     * and the block body is everything indented further than that.
     */
    private static int runKeyColumn(String line) {
        Matcher matcher = RUN_STEP_KEY.matcher(line);
        return matcher.find() ? matcher.start(1) : -1;
    }

    /**
     * r8. The formatter and Checkstyle bind to {@code validate}, so every lifecycle
     * build in the workflow paid for them — five jobs grading the identical commit.
     * The downstream ones now pass {@code -Dformatter.skip=true
     * -Dcheckstyle.skip=true}, which is fine exactly as long as the job that OWNS
     * the style verdict still does not. Add those flags to
     * {@code ./mvnw clean test} as well and the gates this whole class exists to
     * arm are off everywhere, with a green pipeline and a diff that reads like a
     * performance tweak.
     */
    @Test
    @DisplayName("at least one CI job still runs the style gates it is allowed to skip elsewhere")
    void theStyleGatesAreStillArmedInCi() throws Exception {
        List<String> lifecycleBuilds = read(CI_WORKFLOW).lines()
                .map(String::trim)
                .filter(line -> line.contains("./mvnw"))
                .filter(line -> line.contains(" test") || line.contains(" verify") || line.contains(" package")
                        || line.contains(" compile") || line.contains(" install"))
                .toList();

        assertFalse(lifecycleBuilds.isEmpty(), CI_WORKFLOW + " runs no Maven lifecycle build at all");
        assertTrue(lifecycleBuilds.stream()
                .anyMatch(line -> !line.contains("-Dcheckstyle.skip") && !line.contains("-Dformatter.skip")),
                "every Maven lifecycle invocation in " + CI_WORKFLOW + " skips Checkstyle and/or the formatter, so"
                        + " neither gate can fail anything in CI. The downstream jobs may skip them (they are"
                        + " `needs: build-and-test`); the build-and-test job may not. Found: " + lifecycleBuilds);
    }

    /**
     * The {@code code} paths filter decides whether Build &amp; Test runs at all,
     * and a skipped required check still satisfies branch protection — so a file
     * the filter does not name can change with no job having graded it.
     * <p>
     * {@code README.md} and {@code AGENTS.md} are build inputs, not prose:
     * {@code ComposeStackTest} parses the README's compose commands and
     * {@link #checkstyleImportGateScopeMatchesTheDocs} reads AGENTS.md. Neither was
     * in the filter, so a PR that touched only one of those contracts skipped the
     * single test that grades it, and a stale compose command could merge green.
     * <p>
     * Derived from the test sources rather than listing the two by name: a
     * hard-coded pair stays green the day a third root document acquires a test and
     * misses the filter, which is the same ungraded-contract shape one document
     * along.
     */
    @Test
    @DisplayName("the backend CI paths filter covers every repo-root document a test grades")
    void ciBackendFilterCoversTheRootDocumentsTestsGrade() throws Exception {
        List<String> patterns = ciFilterPatterns("backend");
        List<String> documents = rootDocumentsReadByTests();

        assertFalse(documents.isEmpty(),
                "found no repo-root document opened by any test, so this assertion grades nothing. The sweep looks"
                        + " for a single-segment Path.of literal ending in .md — if the tests now reach those files"
                        + " some other way, teach the sweep that shape rather than leaving it vacuous.");

        List<String> unfiltered = documents.stream().filter(document -> !patterns.contains(document)).toList();

        assertEquals(List.of(), unfiltered,
                "these repo-root documents are graded by a test but appear in no `backend` path filter in " + CI_WORKFLOW
                        + ", so a PR that changes only one of them resolves backend=false and skips Build & Test — and a"
                        + " skipped required check still satisfies branch protection, so it merges with the contract"
                        + " ungraded. Current filter: " + patterns);
    }

    /**
     * On a pull request, Build &amp; Test and Integration Tests gate on the
     * {@code backend} filter instead of {@code code}, so that a change confined to
     * {@code ui/} does not run the Java suite. That is only safe while
     * {@code backend} is exactly {@code code} minus the frontends, plus the UI
     * markdown the documentation tests walk: a path added to {@code code} and
     * forgotten in {@code backend} would silently stop running the Java suite on
     * the pull requests that touch it.
     */
    @Test
    @DisplayName("the backend path filter is the code filter minus the frontends, plus the test-only files")
    void ciBackendFilterIsTheCodeFilterMinusTheFrontends() throws Exception {
        List<String> expected = new ArrayList<>(ciFilterPatterns("code"));
        assertTrue(expected.remove("ui/**"),
                "the `code` filter no longer lists ui/**, but the frontends ship inside the image. Found: " + expected);
        expected.addAll(
                List.of("ui/**/*.md", "docs-site/**/*.md", "README.md", "AGENTS.md", ".githooks/**",
                        ".github/dependabot.yml", ".gitignore"));
        List<String> backend = ciFilterPatterns("backend");

        assertEquals(expected.stream().sorted().toList(), backend.stream().sorted().toList(),
                "the `backend` filter in " + CI_WORKFLOW + " must be the `code` filter without ui/** and with"
                        + " ui/**/*.md, docs-site/**/*.md, README.md, AGENTS.md, .githooks/**, .github/dependabot.yml"
                        + " and .gitignore (only tests read"
                        + " those). Build & Test gates on it for"
                        + " pull requests, so a path that is in `code` but not here skips the Java suite on every PR"
                        + " that touches only that path.");
    }

    /**
     * The Integration Tests job skips surefire ({@code -DskipUTs=true}) because
     * Build &amp; Test runs the unit tests on the same commit. The merged coverage
     * gate (the Coverage Gate job) still needs their execution data: without
     * {@code target/jacoco.exec} handed over it would grade integration-test
     * coverage alone against the 90/80 limits and fail every release, or — if the
     * limits were ever relaxed to make that pass — stop measuring what it claims
     * to. The integration tests' own data takes the same route.
     */
    @Test
    @DisplayName("a CI job that skips the unit tests restores their coverage data for the merged gate")
    void skippedUnitTestsStillFeedTheMergedCoverageGate() throws Exception {
        String ci = read(CI_WORKFLOW);
        assertTrue(ci.contains("-DskipUTs=true"),
                CI_WORKFLOW + " no longer passes -DskipUTs=true; if the unit tests run twice again on purpose, delete"
                        + " this test together with the unit-test-coverage-data hand-off");
        assertEquals(2, ci.split("name: unit-test-coverage-data", -1).length - 1,
                "the unit-test coverage data must be uploaded by Build & Test and downloaded by the Coverage Gate"
                        + " job — exactly one of each");
        assertTrue(ci.contains("path: target/jacoco.exec"),
                "Build & Test must upload target/jacoco.exec, the file the `merge` execution reads");
        assertEquals(2, ci.split("name: integration-test-coverage-data", -1).length - 1,
                "the integration-test coverage data must be uploaded by Integration Tests and downloaded by the"
                        + " Coverage Gate job — exactly one of each");
    }

    /**
     * A job whose {@code needs} names a job GitHub skipped is skipped too — before
     * its own {@code if} is ever evaluated. So a job gated on the {@code code}
     * filter must not depend on one gated on {@code backend}: a pull request
     * confined to {@code ui/} resolves {@code code=true, backend=false}, and the
     * dependent silently does not run, however plainly its own condition says it
     * should — and a skipped required check still satisfies branch protection.
     * <p>
     * This is the trap the UI Gate and E2E Gate aggregators exist to avoid on the
     * publish path. {@code Preflight Dry-Run (PR)} fell into it on the
     * certification path: it listed Build &amp; Test in {@code needs} although it
     * consumes only Build Image's artifact, so every UI-only pull request produced
     * an image that nothing certified.
     * <p>
     * Push-only jobs are exempt, and say so in their own condition: on a push Build
     * &amp; Test gates on {@code code} exactly as they do, so it cannot be the
     * skipped one.
     */
    @Test
    @DisplayName("no pull-request job gated on `code` waits on Build & Test, which gates on `backend`")
    void codeGatedPullRequestJobsDoNotDependOnTheBackendGatedBuild() throws Exception {
        Map<String, String> jobs = ciJobBlocks();
        assertTrue(jobs.containsKey("build-and-test"),
                CI_WORKFLOW + " no longer declares a build-and-test job, so this assertion grades nothing");

        List<String> trapped = new ArrayList<>();
        for (Map.Entry<String, String> job : jobs.entrySet()) {
            String condition = ciJobCondition(job.getValue());
            boolean waitsOnBuildAndTest = ciJobNeeds(job.getValue()).contains("build-and-test");
            boolean pullRequestReachable = !condition.contains("github.event_name == 'push'");
            boolean gatesOnCodeAlone = condition.contains("outputs.code") && !condition.contains("outputs.backend");
            if (waitsOnBuildAndTest && pullRequestReachable && gatesOnCodeAlone && !condition.contains("always()")) {
                trapped.add(job.getKey());
            }
        }

        assertEquals(List.of(), trapped,
                "these jobs in " + CI_WORKFLOW + " run when the `code` filter matches but wait on build-and-test,"
                        + " which runs only when `backend` matches. On a pull request that touches only ui/ the"
                        + " dependency is skipped, so GitHub skips these too and never evaluates their condition."
                        + " Depend on what the job actually consumes, or add always() and grade the results"
                        + " explicitly the way UI Gate does.");
    }

    /**
     * The required checks on {@code main} that are ordinary jobs. A merge queue
     * merges an entry only once every required check has reported on the queue's
     * temporary {@code gh-readonly-queue/main/...} ref. The third required check,
     * CI Gate, runs {@code always()} and deliberately tolerates the PR-only
     * Preflight Dry-Run being skipped; it is graded by its own test below.
     */
    private static final List<String> REQUIRED_CHECKS = List.of("Build & Test", "CodeQL Analysis");

    /**
     * {@code main} is meant to sit behind a merge queue: #1352 renamed a method and
     * #1345 added a test calling the old name, each was green alone, and merged
     * minutes apart they left main's test sources uncompilable. The queue tests the
     * combination first, but only if {@code ci.yml} answers its {@code merge_group}
     * event the right way round on both sides:
     * <ul>
     * <li>the required checks, and every job they {@code need}, must run on it — a
     * required check that never reports holds the entry until the queue's timeout
     * fails it, and one gated on {@code pull_request} or {@code push} never starts
     * there;</li>
     * <li>change detection must not narrow it: the entry is the last look at the
     * combined code before main moves, so detect-changes forces every filter true
     * exactly as it does for a tag;</li>
     * <li>nothing publishes or notifies from it: every job that pushes an image,
     * cuts a release, uploads an SBOM or posts to Slack is reachable only from a
     * push or a tag, or excludes {@code merge_group} by name.</li>
     * </ul>
     */
    @Test
    @DisplayName("ci.yml runs the required checks for merge-queue entries and publishes nothing from them")
    void mergeQueueEntriesRunTheRequiredChecksAndPublishNothing() throws IOException {
        JsonNode workflow = new YAMLMapper().readTree(CI_WORKFLOW.toFile());
        // YAML 1.1 reads a bare `on` as the boolean true; Jackson keeps the key text.
        JsonNode on = workflow.has("on") ? workflow.path("on") : workflow.path("true");
        assertTrue(on.has("merge_group"), CI_WORKFLOW + " no longer triggers on merge_group, so a merge queue on main"
                + " would wait for its required checks forever");
        List<String> types = new ArrayList<>();
        on.path("merge_group").path("types").forEach(type -> types.add(type.asText()));
        assertTrue(types.isEmpty() || types.contains("checks_requested"),
                CI_WORKFLOW + "'s merge_group trigger must include checks_requested, the only activity type: " + types);

        Map<String, String> jobs = ciJobBlocks();
        Map<String, String> idByName = new LinkedHashMap<>();
        for (Map.Entry<String, String> job : jobs.entrySet()) {
            for (String line : job.getValue().split(LINE_FEED, -1)) {
                if (line.startsWith("    name: ")) {
                    idByName.put(line.substring("    name: ".length()).strip(), job.getKey());
                    break;
                }
            }
        }

        List<String> pending = new ArrayList<>();
        for (String check : REQUIRED_CHECKS) {
            String id = idByName.get(check);
            assertNotNull(id, CI_WORKFLOW + " has no job named `" + check + "`, a required status check on main");
            pending.add(id);
        }
        List<String> excluded = new ArrayList<>();
        TreeSet<String> seen = new TreeSet<>();
        while (!pending.isEmpty()) {
            String id = pending.removeLast();
            if (!seen.add(id)) {
                continue;
            }
            String block = jobs.get(id);
            assertNotNull(block, "a required check needs `" + id + "`, which " + CI_WORKFLOW + " does not declare");
            String condition = ciJobCondition(block);
            if (condition.contains("github.event_name == 'pull_request'") || condition.contains("github.event_name == 'push'")
                    || condition.contains("'merge_group'") || condition.contains("refs/tags/")) {
                excluded.add(id + ": " + condition.strip());
            }
            pending.addAll(ciJobNeeds(block));
        }
        assertEquals(List.of(), excluded, "these jobs are, or are needed by, a required check, and their condition"
                + " names an event or a ref, which can keep them from running on a merge-queue entry");

        JsonNode detect = workflow.path("jobs").path("detect-changes");
        String checkPaths = "";
        String resolve = "";
        for (JsonNode step : detect.path("steps")) {
            if (step.path("with").has("filters")) {
                checkPaths = step.path("if").asText();
            }
            if ("result".equals(step.path("id").asText())) {
                resolve = step.path("run").asText();
            }
        }
        assertTrue(checkPaths.contains("github.event_name != 'merge_group'"),
                "detect-changes' path filter must be skipped on merge_group, where every filter is forced: " + checkPaths);
        String forcingBranch = resolve.lines().map(String::strip).filter(line -> line.startsWith("if [[ \"$GITHUB_REF\""))
                .findFirst().orElse("");
        assertTrue(forcingBranch.contains("merge_group"),
                "detect-changes' Resolve step must force every filter true on merge_group in the same branch as tags,"
                        + " so a queue entry runs every test path rather than what one diff suggests: " + forcingBranch);

        List<String> publishing = List.of("sbom", "docker", "release", "smoke-test", "preflight-push", "redhat-publish",
                "post-release", "notify-slack");
        List<String> reachable = new ArrayList<>();
        for (String id : publishing) {
            String block = jobs.get(id);
            assertNotNull(block, CI_WORKFLOW + " no longer has a `" + id + "` job; update this list");
            if (!unreachableOnMergeGroup(jobs, id, new TreeSet<>())) {
                reachable.add(id + ": " + ciJobCondition(block).strip());
            }
        }
        assertEquals(List.of(), reachable, "these jobs publish or notify, and nothing keeps them off a merge-queue entry."
                + " Gate them on `github.event_name == 'push'`, a tag, or `github.event_name != 'merge_group'`");
    }

    /**
     * Whether a job cannot run on {@code merge_group}: its own condition says push,
     * a tag, or not-merge_group, or it needs a job that cannot.
     */
    private static boolean unreachableOnMergeGroup(Map<String, String> jobs, String id, TreeSet<String> visiting) {
        String block = jobs.get(id);
        if (block == null || !visiting.add(id)) {
            return false;
        }
        String condition = ciJobCondition(block);
        if (condition.contains("github.event_name == 'push'") || condition.contains("github.event_name != 'merge_group'")
                || condition.strip().startsWith("startsWith(github.ref, 'refs/tags/')")) {
            return true;
        }
        if (condition.contains("always()")) {
            return false;
        }
        return ciJobNeeds(block).stream().anyMatch(need -> unreachableOnMergeGroup(jobs, need, visiting));
    }

    /**
     * Every job in the workflow, name to raw block. A job header is the only line
     * indented by exactly two spaces that is a bare key.
     */
    private static Map<String, String> ciJobBlocks() throws IOException {
        Map<String, String> jobs = new LinkedHashMap<>();
        String name = null;
        StringBuilder block = new StringBuilder();

        for (String line : read(CI_WORKFLOW).lines().toList()) {
            if (line.matches("^ {2}[A-Za-z0-9_-]+:$")) {
                if (name != null) {
                    jobs.put(name, block.toString());
                }
                name = line.strip().replace(":", "");
                block = new StringBuilder();
            } else if (name != null) {
                block.append(line).append(LINE_FEED);
            }
        }
        if (name != null) {
            jobs.put(name, block.toString());
        }
        return jobs;
    }

    /**
     * A job's own {@code if:}, folded onto one line. Only the four-space form is
     * the job's — anything indented deeper belongs to a step.
     */
    private static String ciJobCondition(String block) {
        StringBuilder condition = new StringBuilder();
        boolean inCondition = false;

        for (String line : block.split(LINE_FEED, -1)) {
            if (line.matches("^ {4}if:.*")) {
                inCondition = true;
                condition.append(line.strip().substring(3).strip()).append(' ');
            } else if (inCondition) {
                if (line.matches("^ {4}[^ ].*")) {
                    break;
                }
                condition.append(line.strip()).append(' ');
            }
        }
        return condition.toString();
    }

    /**
     * The job names listed in a job's {@code needs:}, inline or as a block list.
     */
    private static List<String> ciJobNeeds(String block) {
        List<String> needs = new ArrayList<>();
        boolean inNeeds = false;

        for (String line : block.split(LINE_FEED, -1)) {
            if (line.matches("^ {4}needs:.*")) {
                inNeeds = true;
                needs.addAll(ciSplitNames(line.strip().substring(6)));
            } else if (inNeeds) {
                String stripped = line.strip();
                if (stripped.startsWith("#")) {
                    // A comment inside or after the list. Its words are not job names:
                    // parsing them read docker's NOTE ("still built, pushed, tagged")
                    // as needs on jobs called `pushed` and `tagged`.
                    continue;
                }
                if (!stripped.startsWith("- ")) {
                    break;
                }
                needs.addAll(ciSplitNames(stripped.replaceFirst("^- ", "")));
            }
        }
        return needs;
    }

    private static List<String> ciSplitNames(String raw) {
        return Arrays.stream(raw.replace("[", "").replace("]", "").split(","))
                .map(String::strip)
                .filter(name -> name.matches("[A-Za-z0-9_-]+"))
                .toList();
    }

    /**
     * The globs listed under one named filter of the paths-filter step, unquoted.
     * The list ends at the next key, which is the only line inside the block that
     * is neither a comment nor a {@code - } item.
     */
    private static List<String> ciFilterPatterns(String filterName) throws IOException {
        List<String> patterns = new ArrayList<>();
        boolean inFilter = false;

        for (String line : read(CI_WORKFLOW).lines().toList()) {
            String stripped = line.strip();
            if (!inFilter) {
                inFilter = stripped.equals(filterName + ":");
                continue;
            }
            if (stripped.isEmpty() || stripped.startsWith("#")) {
                continue;
            }
            if (!stripped.startsWith("- ")) {
                break;
            }
            patterns.add(stripped.substring(2).strip().replace("'", "").replace("\"", ""));
        }

        assertFalse(patterns.isEmpty(), CI_WORKFLOW + " declares no '" + filterName + ":' paths filter, so nothing"
                + " here can be checked against it");
        return patterns;
    }

    /** Repo-root documents the test sources open, sorted and de-duplicated. */
    private static List<String> rootDocumentsReadByTests() throws IOException {
        Path testSources = Path.of("src", "test", "java");
        assertTrue(Files.isDirectory(testSources),
                "expected the working directory to be the project root; " + testSources.toAbsolutePath() + " not found");

        TreeSet<String> documents = new TreeSet<>();
        try (Stream<Path> paths = Files.walk(testSources)) {
            for (Path file : paths.filter(path -> path.getFileName().toString().endsWith(".java")).toList()) {
                Matcher matcher = ROOT_DOCUMENT_READ.matcher(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
                while (matcher.find()) {
                    documents.add(matcher.group(1));
                }
            }
        }
        return new ArrayList<>(documents);
    }

    /**
     * U4. Removing the unused {@code swagger-annotations} <em>direct</em>
     * dependency is right — no source imports {@code io.swagger.v3.oas.annotations}
     * — but the artifact does not leave the build with it: swagger-parser, which
     * {@code McpApiToolBuilder} genuinely uses through
     * {@code io.swagger.v3.oas.models}, pulls the same jar transitively two patch
     * versions older. So the declaration has to move to
     * {@code dependencyManagement} rather than disappear, or a cleanup silently
     * downgrades what ships in the image, the SBOM and the Trivy scan.
     */
    @Test
    @DisplayName("swagger-annotations keeps the version it shipped, without a direct dependency")
    void swaggerAnnotationsKeepsItsShippedVersion() throws Exception {
        Document pom = parse(POM);
        Element root = pom.getDocumentElement();

        Element managed = child(child(root, "dependencyManagement").orElseThrow(
                () -> new AssertionError("no <dependencyManagement> in pom.xml")), "dependencies").orElseThrow();
        String managedVersion = children(managed, "dependency").stream()
                .filter(dependency -> "io.swagger.core.v3".equals(childText(dependency, "groupId"))
                        && "swagger-annotations".equals(childText(dependency, "artifactId")))
                .map(dependency -> childText(dependency, "version"))
                .findFirst()
                .orElse(null);

        assertEquals(SWAGGER_ANNOTATIONS_VERSION, managedVersion,
                "io.swagger.core.v3:swagger-annotations must stay managed at " + SWAGGER_ANNOTATIONS_VERSION
                        + ". Unmanaged it resolves to whatever swagger-parser drags in (2.2.52), so removing the"
                        + " declaration is not a removal — the jar still ships, still lands in the CycloneDX SBOM"
                        + " and is still scanned by Trivy, just older, silently reversing a deliberate bump.");

        boolean declaredDirectly = children(child(root, "dependencies").orElseThrow(), "dependency").stream()
                .anyMatch(dependency -> "io.swagger.core.v3".equals(childText(dependency, "groupId"))
                        && "swagger-annotations".equals(childText(dependency, "artifactId")));
        assertFalse(declaredDirectly,
                "swagger-annotations is a version pin, not a usage: nothing imports io.swagger.v3.oas.annotations,"
                        + " so it belongs in <dependencyManagement> and not on the compile classpath");
    }

    /**
     * build-ci-02 / U7. Git stores the executable bit in the tree, and it is what a
     * fresh clone materialises — {@code .githooks/pre-push} was committed 0644, so
     * the force-push guard AGENTS.md tells contributors to activate was skipped
     * outright on Linux and macOS with only an easy-to-miss hint. Windows hid it
     * (core.filemode is false there), and {@code Files.isExecutable} would hide it
     * again, which is why this asks git for the recorded mode instead of the
     * filesystem.
     * <p>
     * CI asserts the same thing, but only in the installer job, which the
     * {@code scripts} paths filter skips on a PR that touches only {@code src/**}
     * and {@code pom.xml} — i.e. on most PRs. This runs in every {@code mvn test}.
     */
    @Test
    @DisplayName("mvnw and the pre-push hook are recorded executable in git")
    void executableBitsAreRecordedInGit() throws Exception {
        TreeMap<String, String> modes = gitFileModes();
        Assumptions.assumeTrue(modes != null,
                "git is not available on PATH, or this is not a git checkout — nothing to read a recorded mode from");

        List<String> offenders = new ArrayList<>();
        for (String path : MUST_BE_EXECUTABLE) {
            String mode = modes.get(path);
            assertNotNull(mode, path + " is not tracked by git");
            if (!"100755".equals(mode)) {
                offenders.add(path + " is " + mode);
            }
        }

        assertEquals(List.of(), offenders,
                "these files must be mode 100755 in the git tree — fix with `git update-index --chmod=+x <path>`."
                        + " A 0644 hook is ignored by git with a hint that scrolls past in push output, so the guard"
                        + " fails silently for exactly the people who opted into it");
    }

    /**
     * The other half of the executable-bit fix: arming a guard also arms its bugs.
     * git hands a pre-push hook the pushed-to remote as {@code $1} — a configured
     * name ({@code origin}, the {@code upstream} of AGENTS.md §2 rule 3's fork
     * layout, a second maintainer remote) or a bare URL when pushing to one — and
     * the shallow-clone recovery fetch named {@code origin} literally while
     * referencing neither {@code $1} nor {@code $2}. On any other remote it
     * therefore queried the wrong repository, the retry missed exactly as the first
     * check did, and a legitimate fast-forward push was refused with a "your local
     * branch has diverged" message that was not true. Latent for as long as the
     * hook was committed 0644 and skipped outright;
     * {@link #executableBitsAreRecordedInGit} is what makes it reachable.
     * <p>
     * Graded from both ends, so re-hardcoding the remote under a different spelling
     * fails too: every {@code git fetch} in the hook has to name the captured
     * {@code "$remote"} and none may name a remote literally. An empty fetch list
     * fails as well — the recovery this grades would then be gone rather than
     * fixed.
     */
    @Test
    @DisplayName("the pre-push hook's recovery fetch queries the remote git passed it")
    void prePushHookFetchesFromThePushedToRemote() throws Exception {
        String hook = read(PRE_PUSH_HOOK);

        assertTrue(hook.contains("remote=\"$1\""),
                PRE_PUSH_HOOK + " must capture the remote git passes as $1. Without it the hook has no idea which"
                        + " repository is being pushed to, and the only remaining way to write the recovery fetch is"
                        + " to guess one.");

        List<String> fetches = hook.lines()
                .map(String::strip)
                .filter(line -> line.startsWith("git fetch"))
                .toList();

        assertFalse(fetches.isEmpty(),
                PRE_PUSH_HOOK + " no longer fetches anything, so this assertion grades nothing. The fetch exists to"
                        + " rescue a truncated-history clone, where the remote commit is simply absent locally and"
                        + " every push then reads as a non-fast-forward — restore it rather than deleting this.");

        List<String> offenders = fetches.stream()
                .filter(line -> !line.contains("\"$remote\"") || line.contains(" origin"))
                .toList();

        assertEquals(List.of(), offenders,
                "the recovery fetch must use \"$remote\" — the name (or URL) git handed the hook — and never a"
                        + " hardcoded one. Fetching origin while the push goes to upstream, or to a second maintainer"
                        + " remote, asks a different repository for the commit, so the retry fails the same way the"
                        + " first check did and the hook blocks a push that was a clean fast-forward.");
    }

    /**
     * {@code git ls-files -s} for the paths under test, as
     * {@code path -> recorded mode}. Returns {@code null} when git cannot be run,
     * so the caller can skip rather than fail on a source tree exported without
     * history.
     */
    private static TreeMap<String, String> gitFileModes() throws Exception {
        ProcessBuilder builder = new ProcessBuilder("git", "ls-files", "-s", "--", "mvnw", ".githooks/");
        builder.directory(Path.of("").toAbsolutePath().toFile());
        builder.redirectErrorStream(true);

        Process process;
        try {
            process = builder.start();
        } catch (IOException e) {
            return null;
        }

        TreeMap<String, String> modes = new TreeMap<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                // "<mode> <sha> <stage>\t<path>"
                int tab = line.indexOf('\t');
                int space = line.indexOf(' ');
                if (tab > 0 && space > 0) {
                    modes.put(line.substring(tab + 1).trim(), line.substring(0, space));
                }
            }
        }
        if (!process.waitFor(60, TimeUnit.SECONDS) || process.exitValue() != 0) {
            process.destroyForcibly();
            return null;
        }
        return modes.isEmpty() ? null : modes;
    }

    /**
     * {@code base-image-check.yml} skips raising its digest PR when Dependabot
     * already has one open for the production Dockerfile. It decided that by branch
     * name alone — the first open {@code dependabot/docker/*} PR counted — which
     * was sound only while {@code dependabot.yml} declared a single Docker
     * ecosystem. It now declares three (/src/main/docker, /mcp-sidecar,
     * /.clusterfuzzlite) and all of them push branches under that prefix, so an
     * open sidecar bump reads as "the base image is covered" and suppresses the
     * required production digest PR for as long as it lives — silently, because the
     * skip path reports a green summary line.
     * <p>
     * Graded from both ends: the premise (more than one Docker ecosystem) and the
     * consequence (the skip has to consult the candidate's changed files). Drop
     * either half and the assertion is not vacuous — it fails.
     */
    @Test
    @DisplayName("the base-image job's Dependabot skip identifies the PR by changed file, not branch prefix")
    void baseImageDependabotSkipMatchesTheProductionDockerfile() throws Exception {
        List<String> dockerDirectories = dependabotDockerDirectories();

        assertTrue(dockerDirectories.contains(PRODUCTION_DOCKERFILE_DIRECTORY),
                DEPENDABOT + " no longer watches " + PRODUCTION_DOCKERFILE_DIRECTORY + ", so the skip this test"
                        + " grades has nothing to be about. Found: " + dockerDirectories);
        assertTrue(dockerDirectories.size() > 1,
                "only one docker ecosystem is declared, so this assertion would pass for the wrong reason. It exists"
                        + " because sibling Docker ecosystems share the dependabot/docker/ branch prefix — if they"
                        + " are gone, revisit the skip rather than deleting this. Found: " + dockerDirectories);

        String skipBlock = dependabotSkipBlock();

        assertTrue(skipBlock.contains("--json files"),
                "the Dependabot skip in " + BASE_IMAGE_WORKFLOW + " must ask each candidate PR which files it"
                        + " changes. Selecting on the dependabot/docker/ branch prefix alone matches the"
                        + " mcp-sidecar and .clusterfuzzlite ecosystems too, so their PRs suppress the production"
                        + " base-image digest PR. Block was:\n" + skipBlock);
        assertTrue(skipBlock.contains("\"$DOCKERFILE\""),
                "the skip must compare those changed files against $DOCKERFILE (" + PRODUCTION_DOCKERFILE_DIRECTORY
                        + "/Dockerfile); fetching the file list and not matching on it decides nothing. Block was:\n"
                        + skipBlock);
        assertTrue(skipBlock.contains("--app dependabot"),
                "the candidate listing must select Dependabot's PRs with `gh pr list --app dependabot`, the App"
                        + " filter. `--author app/dependabot` is the user filter and is not guaranteed to return"
                        + " App-authored PRs; an empty candidate list is silent here — the skip simply never fires"
                        + " and the job raises a digest PR duplicating Dependabot's. Block was:\n" + skipBlock);
    }

    /**
     * {@code echo … >> $GITHUB_STEP_SUMMARY} is an unquoted expansion in a
     * redirection — shellcheck SC2086, which actionlint reports for every workflow
     * in this repository. The runner's own paths are space-free today, so nothing
     * has broken; that is exactly why 83 of these accumulated, and a linter with 83
     * standing diagnostics is a linter nobody reads the 84th line of. This branch
     * arms the build's gates, so the workflows get held to the same bar: quote them
     * once, and keep them quoted.
     */
    @Test
    @DisplayName("every GitHub environment-file redirection in the workflows quotes the path")
    void githubEnvironmentFileRedirectionsAreQuoted() throws Exception {
        List<Path> workflows;
        try (Stream<Path> paths = Files.list(WORKFLOWS)) {
            workflows = paths.filter(path -> path.getFileName().toString().endsWith(".yml")).sorted().toList();
        }
        assertFalse(workflows.isEmpty(),
                "found no workflow under " + WORKFLOWS.toAbsolutePath() + ", so this sweep grades nothing —"
                        + " teach it where the workflows moved rather than leaving it vacuous");

        List<String> unquoted = new ArrayList<>();
        for (Path workflow : workflows) {
            List<String> lines = read(workflow).lines().toList();
            for (int i = 0; i < lines.size(); i++) {
                if (UNQUOTED_GITHUB_FILE_REDIRECTION.matcher(lines.get(i)).find()) {
                    unquoted.add(workflow + ":" + (i + 1) + "  " + lines.get(i).strip());
                }
            }
        }

        assertEquals(List.of(), unquoted,
                "these redirections expand a runner-supplied path unquoted (shellcheck SC2086, via actionlint)."
                        + " Write >> \"$GITHUB_STEP_SUMMARY\", not >> $GITHUB_STEP_SUMMARY");
    }

    /**
     * The directory of every {@code package-ecosystem: docker} entry in
     * {@code dependabot.yml}, in file order.
     */
    private static List<String> dependabotDockerDirectories() throws IOException {
        List<String> directories = new ArrayList<>();
        boolean inDockerEcosystem = false;

        for (String line : read(DEPENDABOT).lines().toList()) {
            String stripped = line.strip();
            if (stripped.startsWith("- package-ecosystem:")) {
                inDockerEcosystem = stripped.endsWith("docker");
            } else if (inDockerEcosystem && stripped.startsWith("directory:")) {
                directories.add(stripped.substring("directory:".length()).strip().replace("\"", "").replace("'", ""));
                inDockerEcosystem = false;
            }
        }
        return directories;
    }

    /**
     * The shell lines of the Dependabot de-duplication in
     * {@code base-image-check.yml}: from the first {@code DEPENDABOT_PR=}
     * assignment through the guard that acts on it. Everything that decides the
     * skip is inside; a decision made outside it would leave the guard reading a
     * variable nothing set.
     */
    private static String dependabotSkipBlock() throws IOException {
        List<String> lines = read(BASE_IMAGE_WORKFLOW).lines().toList();
        int start = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).strip().startsWith("DEPENDABOT_PR=")) {
                start = i;
                break;
            }
        }
        assertTrue(start >= 0, BASE_IMAGE_WORKFLOW + " no longer sets DEPENDABOT_PR, so the skip this test grades"
                + " is gone — remove the test deliberately or restore the guard, do not leave it passing vacuously");

        boolean guarded = false;
        StringBuilder block = new StringBuilder();
        for (int i = start; i < lines.size(); i++) {
            block.append(lines.get(i)).append('\n');
            if (lines.get(i).strip().startsWith("if [ -n \"$DEPENDABOT_PR\" ]")) {
                guarded = true;
                break;
            }
        }
        // Without this the extraction degrades into "everything from DEPENDABOT_PR=
        // to end of file" when the guard is deleted, and the rest of the workflow
        // still contains both `--json files` and `"$DOCKERFILE"` further down — so
        // the caller's assertions would go on passing while the skip they grade no
        // longer exists. A sweep that cannot find its end marker has to say so.
        assertTrue(guarded, BASE_IMAGE_WORKFLOW + " sets DEPENDABOT_PR but nothing guards on it any more:"
                + " no `if [ -n \"$DEPENDABOT_PR\" ]` follows the assignment, so the de-duplication decides"
                + " nothing and the digest PR is raised on top of Dependabot's");
        return block.toString();
    }

    /**
     * A Jackson data-format module used by the sources but only reachable through
     * somebody else's dependency tree is a compile that breaks on an unrelated
     * upgrade. {@code jackson-dataformat-yaml} was exactly that: {@code
     * ComposeStackTest} and {@code InfrastructureIT} parse the compose files with
     * {@code YAMLMapper} while the pom declared only the CSV and XML modules —
     * {@code quarkus-jackson} does not supply YAML, so the classpath entry came
     * from {@code json-schema-validator}'s transitive tree and would have vanished
     * with it.
     */
    @Test
    @DisplayName("every Jackson data-format module the sources import is declared in pom.xml")
    void jacksonDataFormatModulesAreDeclaredDirectly() throws Exception {
        TreeSet<String> imported = new TreeSet<>();
        for (Path sourceRoot : List.of(Path.of("src", "main", "java"), Path.of("src", "test", "java"))) {
            assertTrue(Files.isDirectory(sourceRoot),
                    "expected the working directory to be the project root; " + sourceRoot.toAbsolutePath() + " not found");
            try (Stream<Path> paths = Files.walk(sourceRoot)) {
                for (Path file : paths.filter(path -> path.getFileName().toString().endsWith(".java")).toList()) {
                    Matcher matcher = JACKSON_DATAFORMAT_IMPORT.matcher(Files.readString(file, StandardCharsets.UTF_8));
                    while (matcher.find()) {
                        imported.add("jackson-dataformat-" + matcher.group(1));
                    }
                }
            }
        }

        assertFalse(imported.isEmpty(),
                "found no com.fasterxml.jackson.dataformat import anywhere in the sources, so this assertion grades"
                        + " nothing — teach the sweep the shape the imports now take rather than leaving it vacuous");

        Element dependencies = child(parse(POM).getDocumentElement(), "dependencies").orElseThrow();
        TreeSet<String> declared = new TreeSet<>();
        for (Element dependency : children(dependencies, "dependency")) {
            if ("com.fasterxml.jackson.dataformat".equals(childText(dependency, "groupId"))) {
                declared.add(childText(dependency, "artifactId"));
            }
        }

        List<String> undeclared = imported.stream().filter(module -> !declared.contains(module)).toList();

        assertEquals(List.of(), undeclared,
                "these Jackson data-format modules are imported by the sources but declared by no direct dependency"
                        + " in pom.xml, so they are on the classpath only for as long as some other artifact keeps"
                        + " dragging them in — an unrelated dependency bump then breaks the compile. Declared: "
                        + declared);
    }

    /**
     * {@code docker} publishes, signs and attests the image, so every job whose
     * failure should stop that has to be one of its {@code needs}. The auth tier
     * ({@code e2e-auth}, the only job that sends a real token) was missing, so a
     * push whose one failure was authorization still shipped. Graded against
     * {@code e2e-gate}'s own list rather than a copy here: whatever the E2E gate
     * requires, docker requires too, and it requires the gate itself.
     */
    @Test
    @DisplayName("docker waits on the E2E gate and on every job the gate grades")
    void dockerNeedsEveryE2eJob() throws Exception {
        Map<String, String> jobs = ciJobBlocks();
        assertTrue(jobs.containsKey("e2e-gate") && jobs.containsKey("docker"),
                CI_WORKFLOW + " no longer declares both e2e-gate and docker, so this assertion grades nothing");

        List<String> dockerNeeds = ciJobNeeds(jobs.get("docker"));
        List<String> gateNeeds = ciJobNeeds(jobs.get("e2e-gate"));
        assertTrue(gateNeeds.contains("e2e-auth"), "e2e-gate no longer grades e2e-auth: " + gateNeeds);

        List<String> missing = new ArrayList<>(gateNeeds);
        missing.add("e2e-gate");
        missing.removeAll(dockerNeeds);
        assertEquals(List.of(), missing,
                "docker in " + CI_WORKFLOW + " must need these, or an image whose E2E tier failed is still pushed,"
                        + " tagged, signed and attested");
    }

    /**
     * {@code ci-gate} is the required status check and what the merge queue waits
     * for. Whatever stops {@code docker} from publishing has to stop a merge too,
     * or a commit lands on main that main's own push run then refuses to ship; so
     * its {@code needs} are graded against docker's own list rather than a copy
     * here. It must run {@code always()}: GitHub treats a skipped required check as
     * passed, so a gate that can be skipped is no gate. And it must not tolerate a
     * skip on a merge-queue run, where every job is forced to run.
     * <p>
     * Nor a Secret Scanning failure. An earlier version of this branch excused one
     * when the PR added fingerprints covering its own findings (and, on main and in
     * the queue, let such fingerprints approve findings), so a PR adding a secret
     * plus its own ignore entry could get a green gate and publish. On a pull
     * request the scan uses main's config, so a PR cannot allowlist its own finding
     * (and its commit-scoped fingerprint would not match the rewritten commit on
     * main either); this test keeps it that way.
     */
    @Test
    @DisplayName("CI Gate needs everything docker needs plus the lints, always runs, and is strict in the merge queue")
    void ciGateBlocksWhateverBlocksPublishing() throws Exception {
        Map<String, String> jobs = ciJobBlocks();
        assertTrue(jobs.containsKey("ci-gate") && jobs.containsKey("docker"),
                CI_WORKFLOW + " no longer declares both ci-gate and docker, so this assertion grades nothing");

        List<String> gateNeeds = ciJobNeeds(jobs.get("ci-gate"));
        List<String> missing = new ArrayList<>(ciJobNeeds(jobs.get("docker")));
        missing.addAll(List.of("shell-lint", "manifest-lint", "release-pointers", "preflight-check"));
        missing.removeAll(gateNeeds);
        assertEquals(List.of(), missing,
                "ci-gate in " + CI_WORKFLOW + " must need these: each one blocks publishing (or is a lint whose skip"
                        + " merges an ungraded change), so a merge that ignored it lands a commit main will not ship");

        assertEquals("always()", ciJobCondition(jobs.get("ci-gate")).strip(),
                "ci-gate must be `if: always()`: a skipped required check counts as passed");
        String gate = jobs.get("ci-gate");
        assertTrue(gate.contains("[ \"$EVENT\" = \"merge_group\" ] && [ \"$r\" = \"skipped\" ]"),
                "ci-gate must fail on ANY skipped need on a merge_group run, not only on the jobs it names one by"
                        + " one: every job is forced to run there, so a skip means it was never graded");
        // No Secret Scanning tolerance anywhere. A PR that adds a secret and its own
        // .gitleaksignore fingerprint must not get a green CI Gate or publish: the
        // gate grades gitleaks like every other need, and the job itself has no
        // outputs, approval mapping or re-scan that could turn a finding green.
        // Comment lines are dropped first (a block also carries the next job's
        // header comment). Two lines legitimately name gitleaks: the needs list, and
        // the list of jobs every change requires, which must keep it.
        String requireAlways = "for job in codeql codeql-ui gitleaks e2e-gate ui-gate; do require \"$job\" true; done";
        assertTrue(gate.contains(requireAlways),
                "ci-gate must require Secret Scanning to succeed on every change: " + requireAlways);
        String gateScript = gate.lines()
                .filter(line -> !line.strip().startsWith("#") && !line.strip().startsWith("needs:"))
                .filter(line -> !line.strip().equals(requireAlways))
                .collect(Collectors.joining(LINE_FEED));
        assertFalse(gateScript.contains("gitleaks"),
                "ci-gate must not special-case Secret Scanning: a PR whose finding is covered by a fingerprint it adds"
                        + " itself would get a green gate. Found a gitleaks reference in the ci-gate script");
        String gitleaks = jobs.get("gitleaks");
        String gitleaksCode = gitleaks.lines()
                .filter(line -> !line.strip().startsWith("#"))
                .collect(Collectors.joining(LINE_FEED));
        for (String tolerance : List.of("outputs:", "GITHUB_OUTPUT", "APPROVAL_BASE", "APPROVED", "--exit-code 2",
                "Re-scan with")) {
            assertFalse(gitleaksCode.contains(tolerance),
                    "the gitleaks job must fail on every finding, with nothing that approves one or reports a"
                            + " finding as tolerable downstream. Found: " + tolerance);
        }
        assertTrue(gitleaksCode.contains("./gitleaks git --redact=100 --no-banner --ignore-gitleaks-allow --exit-code 1 --log-opts=\"$LOG_OPTS\" ."),
                "the scan must run with --exit-code 1 over this event's range, so any finding fails the job, and with"
                        + " --ignore-gitleaks-allow, or a change allowlists its own finding with a gitleaks:allow comment");
        assertTrue(gitleaksCode.contains("if: github.event_name == 'pull_request' || github.event_name == 'merge_group'")
                && gitleaksCode.contains("for f in .gitleaksignore .gitleaks.toml; do"),
                "pull-request and merge-queue runs must scan with main's .gitleaks.toml and .gitleaksignore, or a"
                        + " change loosens the rules it is scanned with or allowlists its own finding");
        assertTrue(gitleaksCode.contains("git cat-file blob \"$1:.gitleaksignore\" | LC_ALL=C sort -u")
                && gitleaksCode.contains("ADDED=$(LC_ALL=C comm -13"),
                "the .gitleaksignore validator must read blobs (git cat-file), which no .gitattributes setting can"
                        + " alter, without hiding a read error behind 2>/dev/null");
        assertTrue(gitleaksCode.contains("LC_ALL=C grep -a -vE \"$1\" || rc=$?")
                && gitleaksCode.contains("[ \"$rc\" -le 1 ] || return \"$rc\""),
                "the fingerprint validator must run grep as LC_ALL=C grep -a (in a UTF-8 locale grep drops a line with"
                        + " an invalid byte) and fail on a grep error instead of reading it as `no line left`");
        assertFalse(gitleaksCode.replace(" ", "").matches("(?s).*\\|\\|(true|:)(\\s|$).*"),
                "the gitleaks job must fail closed: `|| true` / `|| :` turns a failed read, grep or scan into success");
        assertFalse(gitleaksCode.contains("continue-on-error"),
                "the gitleaks job must not use continue-on-error: it turns a finding into a green job");
        List<String> stepConditions = gitleaksCode.lines()
                .map(String::strip)
                .filter(line -> line.startsWith("if:"))
                .toList();
        assertEquals(List.of("if: github.event_name == 'pull_request' || github.event_name == 'merge_group'"),
                stepConditions,
                "only the base-config restore may be conditional in the gitleaks job: a condition on the job, the"
                        + " validation or the scan step lets an event pass unscanned");
        assertTrue(gitleaksCode.contains("is a symbolic link; it must be a regular file")
                && gitleaksCode.contains("is not a regular file"),
                "the validator must refuse a symlinked (or otherwise non-regular) .gitleaksignore, which cat-file reads"
                        + " as the link target");
        assertTrue(gitleaksCode.contains("gains lines that are not commit:path:rule:line fingerprints")
                && gitleaksCode.contains("'^[0-9a-f]{40}:[^:]+:[A-Za-z0-9_-]+:[0-9]+[[:space:]]*$'"),
                "a .gitleaksignore line that is not a commit-scoped fingerprint must fail the run: gitleaks honours"
                        + " commit-less entries, which would silence that finding in every future commit");
        assertFalse(gitleaksCode.contains("git diff --no-color -U0"),
                "added .gitleaksignore lines must come from comparing the two blobs' lines (git cat-file): a diff honours"
                        + " .gitattributes, so `.gitleaksignore -diff` would hide every addition, and filtering +++ headers"
                        + " drops an added '++path:rule:line' entry");
        assertTrue(gitleaksCode.contains("attributes=$(git rev-parse --git-path info/attributes)")
                && gitleaksCode.contains("printf '* diff\\n' >> \"$attributes\""),
                "the scans must override .gitattributes (`* diff` in .git/info/attributes): a `-diff` or `binary`"
                        + " attribute makes git log -p print \"Binary files differ\", so gitleaks never sees that file");
        assertTrue(read(CI_WORKFLOW).contains("merge_group:"),
                CI_WORKFLOW + " no longer triggers on merge_group, so the merge queue would wait for checks forever");
    }

    /**
     * A job condition without a status function gets GitHub's implicit
     * {@code success()}, which grades every job upstream — not only the listed
     * {@code needs}. {@code ui-gate} passes skipped ui-* jobs on purpose, so any
     * job behind it that relies on the implicit {@code success()} is skipped on
     * every push that does not touch {@code ui/}. That is how backend-only merges
     * stopped publishing their {@code -b} image (2026-09-15 to 2026-10-21) with
     * every test green. Tag-only jobs are exempt: detect-changes forces
     * {@code ui=true} for a tag, so the ui-* jobs always run there.
     */
    @Test
    @DisplayName("no job behind ui-gate that runs on a non-tag push relies on the implicit success()")
    void jobsBehindUiGateGradeTheirNeedsExplicitly() throws Exception {
        Map<String, String> jobs = ciJobBlocks();
        assertTrue(jobs.containsKey("ui-gate") && jobs.containsKey("docker"),
                CI_WORKFLOW + " no longer declares both ui-gate and docker, so this assertion grades nothing");

        List<String> trapped = new ArrayList<>();
        for (String job : jobs.keySet()) {
            String condition = ciJobCondition(jobs.get(job)).replaceFirst("^\\$\\{\\{\\s*", "");
            boolean behindUiGate = !job.equals("ui-gate") && dependsOn(jobs, job, "ui-gate", new TreeSet<>());
            boolean tagOnly = condition.startsWith("startsWith(github.ref, 'refs/tags/')");
            // Only always() and cancelled() lift the upstream-wide grading. An explicit
            // success() grades the same ancestors as the implicit one, and failure()
            // never runs on a green build.
            boolean statusFunction = condition.matches(".*\\b(always|cancelled)\\(\\).*");
            if (behindUiGate && !tagOnly && !statusFunction) {
                trapped.add(job);
            }
        }
        assertEquals(List.of(), trapped, "these jobs in " + CI_WORKFLOW + " are skipped on every backend-only push, because"
                + " their implicit success() also grades the skipped ui-* jobs behind ui-gate. Start the condition with"
                + " !cancelled() and grade the needs explicitly, as docker does.");

        String docker = ciJobCondition(jobs.get("docker"));
        for (String gate : List.of("!cancelled()", "!contains(needs.*.result, 'failure')", "!contains(needs.*.result, 'cancelled')",
                "!contains(needs.*.result, 'skipped')")) {
            assertTrue(docker.contains(gate), "docker in " + CI_WORKFLOW + " must keep `" + gate + "`: without the implicit"
                    + " success() it is what stops a failed or skipped need from publishing an image");
        }
        assertFalse(docker.contains("always()"), "docker must not use always(); see the NOTE above its condition");
    }

    private static boolean dependsOn(Map<String, String> jobs, String job, String target, TreeSet<String> visited) {
        if (!visited.add(job) || !jobs.containsKey(job)) {
            return false;
        }
        for (String need : ciJobNeeds(jobs.get(job))) {
            if (need.equals(target) || dependsOn(jobs, need, target, visited)) {
                return true;
            }
        }
        return false;
    }

    /**
     * One Node version, written four times: {@code pom.xml}'s {@code node.version}
     * (what the shipped UI is built with), ci.yml's {@code NODE_VERSION} (every
     * {@code setup-node}), {@code mise.toml} and {@code docs-site/.nvmrc}. CI used
     * a floating {@code 22} while the jar was built with a pinned 22.x.
     * <p>
     * And the archive frontend-maven-plugin unpacks for the shipped build is
     * checked against a pinned SHA-256 first, because the plugin verifies nothing
     * itself.
     */
    @Test
    @DisplayName("Node is pinned to one version everywhere, and the shipped build verifies its archive")
    void nodeVersionIsPinnedOnceAndVerified() throws Exception {
        String ci = read(CI_WORKFLOW);
        Matcher ciVersion = Pattern.compile("(?m)^  NODE_VERSION: \"([^\"]+)\"$").matcher(ci);
        assertTrue(ciVersion.find(), CI_WORKFLOW + " declares no workflow-level NODE_VERSION");

        Matcher pomVersion = Pattern.compile("<node\\.version>v?([^<]+)</node\\.version>").matcher(read(POM));
        assertTrue(pomVersion.find(), POM + " declares no node.version");
        Matcher miseVersion = Pattern.compile("(?m)^node = \"([^\"]+)\"$").matcher(read(Path.of("mise.toml")));
        assertTrue(miseVersion.find(), "mise.toml pins no node version");

        assertEquals(pomVersion.group(1), ciVersion.group(1), "ci.yml NODE_VERSION must equal pom.xml node.version");
        assertEquals(pomVersion.group(1), miseVersion.group(1), "mise.toml's node must equal pom.xml node.version");
        // The docs site builds locally with nvm and on Vercel; .nvmrc is the version
        // both read.
        assertEquals(pomVersion.group(1), read(Path.of("docs-site", ".nvmrc")).strip(),
                "docs-site/.nvmrc must equal pom.xml node.version");

        // Any workflow, not just ci.yml. `env.NODE_VERSION` resolves only inside the
        // workflow that declares it — an undeclared one is an empty string, which
        // setup-node treats as "no version" — so a workflow that uses it must also
        // declare it, at the pom's value.
        Pattern declared = Pattern.compile("(?m)^\\s+NODE_VERSION: \"([^\"]+)\"$");
        List<String> floating = new ArrayList<>();
        try (Stream<Path> workflows = Files.list(WORKFLOWS)) {
            for (Path workflow : workflows.filter(p -> p.toString().endsWith(".yml")).toList()) {
                String body = read(workflow);
                Matcher declaration = declared.matcher(body);
                String version = declaration.find() ? declaration.group(1) : null;
                for (String line : body.lines().toList()) {
                    if (!line.strip().startsWith("node-version:")) {
                        continue;
                    }
                    if (!line.contains("${{ env.NODE_VERSION }}")) {
                        floating.add(workflow.getFileName() + ": " + line.strip());
                    } else if (!pomVersion.group(1).equals(version)) {
                        floating.add(workflow.getFileName() + " uses env.NODE_VERSION but declares "
                                + (version == null ? "none" : "\"" + version + "\""));
                    }
                }
            }
        }
        assertEquals(List.of(), floating, "every setup-node must use ${{ env.NODE_VERSION }}, declared in the same"
                + " workflow as \"" + pomVersion.group(1) + "\" (pom.xml node.version)");

        assertTrue(Pattern.compile("(?m)^  NODE_SHA256_LINUX_X64: \"[0-9a-f]{64}\"$").matcher(ci).find(),
                CI_WORKFLOW + " must pin NODE_SHA256_LINUX_X64 to the archive's SHA-256");
        String buildImage = ciJobBlocks().get("build-image");
        int verify = buildImage.indexOf("sha256sum -c");
        int build = buildImage.indexOf("./mvnw clean package");
        assertTrue(verify > 0 && build > verify,
                "build-image must verify the Node archive (sha256sum -c) before the Maven build that unpacks it");
        assertTrue(buildImage.contains(".m2/repository/com/github/eirslett/node/${NODE_VERSION}")
                && buildImage.contains("node-${NODE_VERSION}-linux-x64.tar.gz"),
                "build-image must place the archive where frontend-maven-plugin's RepositoryCacheResolver looks");
    }

    /**
     * {@code !.claude/} without a leading slash matched a {@code .claude/}
     * directory at any depth, while the {@code .claude/*} re-exclusion (slash in
     * the middle) was root-only — so a nested {@code ui/chat/.claude/} came back
     * into git with its {@code settings.local.json}. Asked of git itself, since
     * gitignore precedence is exactly the thing that is easy to reason about
     * wrongly.
     */
    @Test
    @DisplayName("nested .claude directories stay ignored; the tracked skills do not")
    void nestedClaudeDirectoriesStayIgnored() throws Exception {
        Boolean nested = gitIgnores("ui/chat/.claude/settings.local.json");
        Assumptions.assumeTrue(nested != null, "git is not available on PATH, or this is not a git checkout");

        assertTrue(nested, "ui/chat/.claude/settings.local.json must be ignored");
        assertTrue(gitIgnores("src/.claude/worktrees/x/pom.xml"), "a nested .claude/ anywhere must be ignored");
        assertTrue(gitIgnores(".claude/settings.local.json"), "the root .claude/ is ignored apart from skills/");
        assertFalse(gitIgnores(".claude/skills/ship-pr/SKILL.md"), "the root .claude/skills/ is tracked");
        assertFalse(gitIgnores("ui/manager/.claude/skills/eddi-ui/SKILL.md"), "the Manager's skills are tracked");
        assertFalse(gitIgnores("ui/manager/.claude/launch.json"), "the Manager's launch.json is tracked");
        assertTrue(gitIgnores("ui/manager/.claude/settings.local.json"), "the Manager's local settings are ignored");
        assertTrue(gitIgnores("ui/manager/.claude/worktrees/x/pom.xml"),
                "a worktree Claude Code creates under ui/manager/.claude must be ignored");
    }

    /**
     * {@code git check-ignore --no-index} for one path: whether the ignore rules
     * exclude it regardless of whether it is tracked, or {@code null} when git
     * cannot be run.
     */
    private static Boolean gitIgnores(String path) throws Exception {
        ProcessBuilder builder = new ProcessBuilder("git", "check-ignore", "-q", "--no-index", "--", path);
        builder.directory(Path.of("").toAbsolutePath().toFile());
        // Only the exit code matters. Discarding the output (rather than reading it
        // to EOF first) keeps the 60-second timeout below effective.
        builder.redirectErrorStream(true);
        builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        Process process;
        try {
            process = builder.start();
        } catch (IOException e) {
            return null;
        }
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            return null;
        }
        // 0 = ignored, 1 = not ignored, anything else = git could not answer
        return switch (process.exitValue()) {
            case 0 -> true;
            case 1 -> false;
            default -> null;
        };
    }

    /**
     * The vitest family must move together (exact peer pins), and a group with no
     * {@code applies-to} covers version updates only — so each npm ecosystem that
     * groups vitest for version updates needs a security-update group for it too,
     * ahead of the catch-all security group, since a package lands in the first
     * group that matches.
     */
    @Test
    @DisplayName("each npm ecosystem that groups vitest does so for security updates too")
    void vitestIsGroupedForSecurityUpdates() throws Exception {
        JsonNode updates = new YAMLMapper().readTree(DEPENDABOT.toFile()).path("updates");
        int graded = 0;
        for (JsonNode update : updates) {
            JsonNode groups = update.path("groups");
            if (!"npm".equals(update.path("package-ecosystem").asText()) || !groups.has("vitest")) {
                continue;
            }
            graded++;
            String directory = update.path("directory").asText();
            String vitestSecurity = null;
            String catchAll = null;
            for (Map.Entry<String, JsonNode> group : groups.properties()) {
                if (!"security-updates".equals(group.getValue().path("applies-to").asText())) {
                    continue;
                }
                List<String> patterns = new ArrayList<>();
                group.getValue().path("patterns").forEach(p -> patterns.add(p.asText()));
                if (vitestSecurity == null && patterns.contains("vitest") && patterns.contains("@vitest/*")) {
                    vitestSecurity = group.getKey();
                }
                if (catchAll == null && patterns.contains("*")) {
                    catchAll = group.getKey();
                }
            }
            assertNotNull(vitestSecurity, directory + ": no security-update group holds vitest and @vitest/*");
            List<String> order = new ArrayList<>();
            groups.fieldNames().forEachRemaining(order::add);
            assertTrue(catchAll == null || order.indexOf(vitestSecurity) < order.indexOf(catchAll),
                    directory + ": " + vitestSecurity + " must be declared before " + catchAll
                            + ", or the catch-all claims vitest first");
        }
        // One entry since the UIs became one npm workspace (/ui, one lockfile).
        assertTrue(graded >= 1, "expected the /ui workspace entry to group vitest; graded " + graded);
    }

    /**
     * The Slack job reports on the others and gates nothing. {@code curl -sf}
     * failed it on any webhook refusal (exit 22), adding a second red job to every
     * failing run.
     */
    @Test
    @DisplayName("a Slack webhook refusal does not fail the notification job")
    void slackNotificationIsBestEffort() throws Exception {
        String notify = ciJobBlocks().get("notify-slack");
        assertNotNull(notify, CI_WORKFLOW + " has no notify-slack job");
        // Shell comments are skipped: the payload's comment names the old `curl -sf`.
        List<String> curls = notify.lines().map(String::strip).filter(l -> !l.startsWith("#") && l.contains("curl ")).toList();
        assertFalse(curls.isEmpty(), "notify-slack no longer posts with curl, so this grades nothing");
        for (String curl : curls) {
            assertTrue(curl.startsWith("if ! curl "),
                    "every curl in notify-slack must be guarded so a delivery failure warns instead of failing: " + curl);
        }
    }

    /**
     * Slack's Block Kit caps a section block at 10 {@code fields} and rejects the
     * whole message over it ({@code invalid_blocks}). {@code notify-slack} posted
     * with {@code curl -sf}, so an eleventh status field did not produce a
     * truncated message — it produced none: every failure and release notification
     * failed, and the only trace was a red step nobody was told about. The statuses
     * now sit in two sections; this keeps each under the cap and keeps every
     * {@code --arg *_icon} rendered somewhere, so splitting the fields cannot
     * quietly drop one.
     */
    @Test
    @DisplayName("the Slack notification stays within Block Kit's 10 fields per section")
    void slackSectionsStayWithinTheFieldCap() throws IOException {
        List<String> lines = read(CI_WORKFLOW).lines().toList();
        int start = lines.indexOf("  notify-slack:");
        assertTrue(start >= 0, CI_WORKFLOW + " has no notify-slack job");
        int end = start + 1;
        while (end < lines.size() && !lines.get(end).matches("  [a-z][\\w-]*:\\s*")) {
            end++;
        }
        List<String> job = lines.subList(start, end);

        List<Integer> sectionSizes = new ArrayList<>();
        List<String> rendered = new ArrayList<>();
        Pattern iconUse = Pattern.compile("\\$(\\w+_icon)");
        for (int i = 0; i < job.size(); i++) {
            if (!job.get(i).strip().equals("fields: [")) {
                continue;
            }
            int count = 0;
            for (int j = i + 1; j < job.size() && !job.get(j).strip().startsWith("]"); j++) {
                if (job.get(j).strip().startsWith("{")) {
                    count++;
                    Matcher m = iconUse.matcher(job.get(j));
                    while (m.find()) {
                        rendered.add(m.group(1));
                    }
                }
            }
            sectionSizes.add(count);
        }
        assertFalse(sectionSizes.isEmpty(), "found no `fields: [` block in notify-slack; this guard no longer reads it");
        for (int size : sectionSizes) {
            assertTrue(size <= 10, "a notify-slack section has " + size + " fields; Slack rejects the whole message above 10."
                    + " Split them into another section. Section sizes: " + sectionSizes);
        }

        List<String> declared = new ArrayList<>();
        Matcher arg = Pattern.compile("--arg (\\w+_icon) ").matcher(String.join("\n", job));
        while (arg.find()) {
            declared.add(arg.group(1));
        }
        assertFalse(declared.isEmpty(), "found no `--arg *_icon` in notify-slack; this guard no longer reads it");
        List<String> missing = declared.stream().filter(d -> !rendered.contains(d)).toList();
        assertEquals(List.of(), missing, "these statuses are computed but no longer rendered in any section");
    }
}
