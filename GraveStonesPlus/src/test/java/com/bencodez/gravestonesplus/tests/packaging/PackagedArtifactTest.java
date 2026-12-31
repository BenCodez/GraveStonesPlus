package com.bencodez.gravestonesplus.tests.packaging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.jar.JarFile;

import org.junit.jupiter.api.Test;

/** Checks the finished plugin JAR, not Maven's test classpath. */
public class PackagedArtifactTest {
    /** A little above the current size, so that a library bundled by accident is noticed. */
    private static final long MAXIMUM_BYTES = 4_200_000;

    private static final String ROOT = "com/bencodez/gravestonesplus/";
    private static final String CORE = ROOT + "advancedcore/";
    private static final String SIMPLE = ROOT + "simpleapi/";
    private static final String RHINO = CORE + "rhino/";

    /** Everything the POM filters out, after relocation. */
    private static final List<String> REMOVED = List.of(
            SIMPLE + "servercomm/http/", SIMPLE + "servercomm/redis/", SIMPLE + "servercomm/mqtt/",
            "redis/clients/", "org/apache/commons/pool2/", "org/json/", "org/eclipse/paho/",
            "org/spongepowered/configurate/", "io/leangen/geantyref/", "net/kyori/option/",
            RHINO + "Interpreter", RHINO + "NativeJava", RHINO + "commonjs/", RHINO + "dtoa/", RHINO + "optimizer/", RHINO + "regexp/", RHINO + "typedarrays/",
            "org/mozilla/javascript/", "org/mozilla/classfile/ClassFileWriter.class", "org/intellij/", "org/jetbrains/", "org/checkerframework/", "org/jspecify/");

    @Test
    void doesNotGrowUnnoticed() throws Exception {
        long size = Files.size(packagedJar());
        System.out.printf("GraveStonesPlus packaged artifact: %,d of %,d bytes%n", size, MAXIMUM_BYTES);
        assertTrue(size < MAXIMUM_BYTES, "The plugin JAR is " + size + " bytes, the limit is " + MAXIMUM_BYTES);
    }

    @Test
    void containsEachLibraryOnceUnderItsRelocatedName() throws Exception {
        try (JarFile jar = new JarFile(packagedJar().toFile())) {
            for (String required : List.of("plugin.yml", "Config.yml", "advancedcoreversion.yml",
                    "Rewards/ExampleBasic.yml", ROOT + "GraveStonesPlus.class",
                    CORE + "AdvancedCorePlugin.class", SIMPLE + "hikari/HikariDataSource.class",
                    SIMPLE + "folialib/impl/SpigotImplementation.class", SIMPLE + "folialib/impl/PaperImplementation.class",
                    SIMPLE + "folialib/impl/FoliaImplementation.class", RHINO + "Parser.class",
                    RHINO + "resources/Messages.properties")) {
                assertNotNull(jar.getEntry(required), "Missing " + required);
            }
            Map<String, Integer> copies = new HashMap<>();
            for (String name : jar.stream().map(entry -> entry.getName()).toList()) {
                assertTrue(REMOVED.stream().noneMatch(name::startsWith), "Unused library content: " + name);
                assertTrue(!name.endsWith(".class") || List.of(ROOT, "io/github/projectunified/unidialog/",
                        "org/slf4j/", "org/mozilla/classfile/ClassFileWriter$").stream().anyMatch(name::startsWith),
                        "Unexpected library or package without relocation: " + name);
                for (String single : List.of("HikariDataSource.class", "FoliaLib.class", "TokenStream.class",
                        "BukkitScheduler.class", "AdvancedCorePlugin.class")) {
                    if (name.endsWith("/" + single)) copies.merge(single, 1, Integer::sum);
                }
            }
            assertEquals(5, copies.size());
            copies.forEach((name, count) -> assertEquals(1, count, "Copies of " + name));
        }
    }

    @Test
    void serviceFilesNameBundledClasses() throws Exception {
        try (JarFile jar = new JarFile(packagedJar().toFile())) {
            for (var entry : jar.stream().filter(e -> !e.isDirectory() && e.getName().startsWith("META-INF/services/"))
                    .toList()) {
                String text = new String(jar.getInputStream(entry).readAllBytes(), StandardCharsets.UTF_8);
                for (String provider : text.lines().map(String::trim).filter(l -> !l.isEmpty() && !l.startsWith("#"))
                        .toList()) {
                    assertNotNull(jar.getEntry(provider.replace('.', '/') + ".class"), entry.getName() + ": " + provider);
                }
            }
        }
    }

    /**
     * Follows every class reference from GraveStonesPlus through AdvancedCore and SimpleAPI. A new use of a removed
     * library fails here instead of on a server. Rhino is covered by the script tests below.
     */
    @Test
    void noReachableClassUsesARemovedLibrary() throws Exception {
        try (JarFile jar = new JarFile(packagedJar().toFile())) {
            Deque<String> open = new ArrayDeque<>();
            Map<String, String> usedBy = new HashMap<>();
            for (String name : jar.stream().map(entry -> entry.getName()).filter(n -> n.endsWith(".class")).toList()) {
                String type = name.substring(0, name.length() - 6);
                // The FoliaLib platform classes are picked by name at run time.
                if (type.startsWith(ROOT) && !type.startsWith(CORE) && !type.startsWith(SIMPLE)
                        || type.startsWith(SIMPLE + "folialib/impl/")) {
                    usedBy.put(type, "GraveStonesPlus");
                    open.add(type);
                }
            }
            while (!open.isEmpty()) {
                String type = open.remove();
                if (type.startsWith(RHINO)) continue;
                for (String used : references(jar.getInputStream(jar.getEntry(type + ".class")).readAllBytes())) {
                    assertTrue(REMOVED.stream().noneMatch(used::startsWith),
                            () -> used + " was removed but is used by " + type + ", used by " + usedBy.get(type));
                    boolean bundled = jar.getEntry(used + ".class") != null;
                    assertTrue(bundled || !used.startsWith(ROOT), () -> used + " is missing, used by " + type);
                    if (bundled && usedBy.putIfAbsent(used, type) == null) open.add(used);
                }
            }
            assertTrue(usedBy.containsKey(CORE + "api/javascript/JavascriptPlaceholderBinder"));
            assertTrue(usedBy.containsKey(SIMPLE + "hikari/HikariDataSource"));
        }
    }

    @Test
    void parserClassesLinkWithoutTheRemovedRhinoPackages() throws Exception {
        try (JarFile jar = new JarFile(packagedJar().toFile()); URLClassLoader loader = isolated()) {
            List<String> types = new ArrayList<>(List.of("Parser", "TokenStream", "CompilerEnvirons", "Context",
                    "ScriptRuntime", "Kit", "Node", "Token", "RhinoException", "EvaluatorException", "EcmaError"));
            jar.stream().map(entry -> entry.getName()).filter(n -> n.startsWith(RHINO + "ast/") && n.endsWith(".class"))
                    .forEach(n -> types.add(n.substring(RHINO.length(), n.length() - 6)));
            assertTrue(types.size() > 80);
            for (String type : types) {
                // Initialization also verifies the class, which loads the types its methods assign.
                assertEquals(loader, Class.forName((RHINO + type).replace('/', '.'), true, loader).getClassLoader());
            }
        }
    }

    @Test
    void scriptsWithPlaceholdersAreStillParsed() throws Exception {
        try (URLClassLoader loader = isolated()) {
            var bind = loader.loadClass((CORE + "api/javascript/JavascriptPlaceholderBinder").replace('/', '.'))
                    .getDeclaredMethod("bind", String.class, Function.class, BiConsumer.class);
            bind.setAccessible(true);
            Function<String, String> values = token -> token.equals("%v%") ? "a'b/c`" : token.equals("%n%") ? "7" : token;
            Map<String, String> expected = Map.ofEntries(
                    Map.entry("%n% >= 5 && 10 % 3 == 1", "$0 >= 5 && 10 % 3 == 1"),
                    Map.entry("'%v%' == \"x\"", "'a\\'b/c`' == \"x\""),
                    Map.entry("/^%v%[0-9]+$/gi.test('q')", "/^a'b\\/c`[0-9]+$/gi.test('q')"),
                    Map.entry("`${1 + %n%} %v%`", "`${1 + $0} a'b/c\\``"),
                    Map.entry("/* %v% */ 1", "/* %v% */ 1"),
                    Map.entry("var o = {a: %n%, 'b': [1.5e3, 0x1F, 0b11, 0o17, 10n, .5]}; o.a",
                            "var o = {a: $0, 'b': [1.5e3, 0x1F, 0b11, 0o17, 10n, .5]}; o.a"),
                    Map.entry("(function f(a, b) { try { throw a } catch (e) { return e } finally { b++ } })(%n%, 2)",
                            "(function f(a, b) { try { throw a } catch (e) { return e } finally { b++ } })($0, 2)"),
                    Map.entry("let g = (x) => x ** 2; const [p, q] = [%n%, 1]; g(p) + q",
                            "let g = (x) => x ** 2; const [p, q] = [$0, 1]; g(p) + q"),
                    Map.entry("for (var i = 0; i < %n%; i++) { switch (i) { case 1: continue; default: break } }",
                            "for (var i = 0; i < $0; i++) { switch (i) { case 1: continue; default: break } }"),
                    Map.entry("do { var k = typeof %n%; delete k.z } while (false); for (var y in {}) {} for (let w of []) {}",
                            "do { var k = typeof $0; delete k.z } while (false); for (var y in {}) {} for (let w of []) {}"),
                    Map.entry("function* z() { yield %n% } label: while (true) { break label } new Date().getTime() ? 1 : 2",
                            "function* z() { yield $0 } label: while (true) { break label } new Date().getTime() ? 1 : 2"));
            for (var script : expected.entrySet()) {
                Map<String, Object> bindings = new HashMap<>();
                Object bound = bind.invoke(null, script.getKey(), values, (BiConsumer<String, Object>) bindings::put);
                assertEquals(script.getValue().replace("$0", "__advancedCorePlaceholder0"), bound);
                assertEquals(script.getValue().contains("$0") ? Map.of("__advancedCorePlaceholder0", 7L) : Map.of(),
                        bindings);
            }
            // Broken scripts are reported as script errors, not as missing classes.
            for (String broken : List.of("%n% +", "'%v%", "/%v%", "`%v%", "if (%n%", "var 1a = %n%", "return %n%; }",
                    "/%v%/zz", "({a: %n%, a b})", "'use strict'; with (%n%) {}", "\"\\u00zz\" + %n%", "let x; let x = %n%",
                    "1.e+ %n%", "0b2 + %n%", "class A { b( %n%")) {
                var failure = assertThrows(InvocationTargetException.class, () -> bind.invoke(null, broken, values,
                        (BiConsumer<String, Object>) (name, value) -> { }), broken);
                assertEquals(IllegalArgumentException.class, failure.getCause().getClass(),
                        () -> broken + ": " + failure.getCause());
            }
        }
    }

    /** Bundled classes come from the packaged JAR only. The server API comes from the test classpath. */
    private static URLClassLoader isolated() throws IOException {
        Path jar = packagedJar();
        Set<String> bundled = new HashSet<>();
        try (JarFile file = new JarFile(jar.toFile())) {
            file.stream().forEach(entry -> bundled.add(entry.getName()));
        }
        return new URLClassLoader(new URL[] { jar.toUri().toURL() }, PackagedArtifactTest.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                String path = name.replace('.', '/');
                boolean own = path.startsWith(ROOT) || REMOVED.stream().anyMatch(path::startsWith);
                if (!own && !bundled.contains(path + ".class")) return super.loadClass(name, resolve);
                synchronized (getClassLoadingLock(name)) {
                    Class<?> loaded = findLoadedClass(name);
                    return loaded == null ? findClass(name) : loaded;
                }
            }
        };
    }

    /** Reads the class names in a class file's constant pool, including those in descriptors. */
    private static Set<String> references(byte[] type) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(type));
        in.readInt();
        in.readInt();
        int count = in.readUnsignedShort();
        String[] text = new String[count];
        List<Integer> classes = new ArrayList<>();
        List<Integer> descriptors = new ArrayList<>();
        for (int i = 1; i < count; i++) {
            int tag = in.readUnsignedByte();
            switch (tag) {
            case 1 -> text[i] = in.readUTF();
            case 3, 4, 9, 10, 11, 17, 18 -> in.readInt();
            case 5, 6 -> {
                in.readLong();
                i++;
            }
            case 7 -> classes.add(in.readUnsignedShort());
            case 8, 19, 20 -> in.readUnsignedShort();
            case 12 -> {
                in.readUnsignedShort();
                descriptors.add(in.readUnsignedShort());
            }
            case 15 -> {
                in.readUnsignedByte();
                in.readUnsignedShort();
            }
            case 16 -> descriptors.add(in.readUnsignedShort());
            default -> throw new IOException("Unknown constant " + tag);
            }
        }
        Set<String> names = new HashSet<>();
        for (int index : classes) {
            if (text[index].startsWith("[")) descriptors.add(index);
            else names.add(text[index]);
        }
        for (int index : descriptors) {
            var matcher = java.util.regex.Pattern.compile("L([^;<]+);").matcher(text[index]);
            while (matcher.find()) names.add(matcher.group(1));
        }
        return names;
    }

    private static Path packagedJar() {
        String configured = System.getProperty("gravestonesplus.packagedJar");
        assertNotNull(configured, "Run this test through the Maven package lifecycle");
        Path jar = Path.of(configured).toAbsolutePath().normalize();
        assertTrue(Files.isRegularFile(jar), "Missing packaged artifact: " + jar);
        return jar;
    }
}
