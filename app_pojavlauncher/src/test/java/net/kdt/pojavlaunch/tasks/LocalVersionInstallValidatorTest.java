package net.kdt.pojavlaunch.tasks;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class LocalVersionInstallValidatorTest {
    private File root;
    private File versions;
    private File libraries;
    private File assets;
    private File resources;
    private File game;
    private File security;

    @Before public void setUp() throws IOException {
        root = Files.createTempDirectory("local-version-test").toFile();
        versions = dir("versions");
        libraries = dir("libraries");
        assets = dir("assets");
        resources = dir("resources");
        game = dir("game");
        security = dir("security");
    }

    @After public void tearDown() throws IOException { delete(root); }

    @Test public void acceptsCompleteVanillaInstallationOffline() throws Exception {
        writeVersion("1.20", "{\"id\":\"1.20\"}");
        write(new File(versions, "1.20/1.20.jar"), "jar");
        validator().validate("1.20");
    }

    @Test public void acceptsCompleteInheritedInstallation() throws Exception {
        writeVersion("modded", "{\"inheritsFrom\":\"1.20\"}");
        writeVersion("1.20", "{}");
        write(new File(versions, "modded/modded.jar"), "modded jar");
        write(new File(versions, "1.20/1.20.jar"), "parent jar");
        validator().validate("modded");
    }

    @Test public void reportsMissingMetadata() throws Exception { expectFailure("missing", "metadata is missing"); }

    @Test public void reportsEmptyMetadata() throws Exception {
        writeVersion("empty", "");
        expectFailure("empty", "metadata is empty");
    }

    @Test public void reportsMalformedAndJsonNullMetadata() throws Exception {
        writeVersion("broken", "{");
        expectFailure("broken", "metadata is invalid");
        writeVersion("null-version", "null");
        expectFailure("null-version", "not a JSON object");
    }

    @Test public void rejectsUnsafeRequestedAndInheritedIds() throws Exception {
        expectFailure("../outside", "Unsafe requested version");
        writeVersion("unsafe-parent", "{\"inheritsFrom\":\"../outside\"}");
        write(new File(versions, "unsafe-parent/unsafe-parent.jar"), "jar");
        expectFailure("unsafe-parent", "Unsafe inheritsFrom");
    }

    @Test public void detectsInheritanceCycle() throws Exception {
        writeVersion("a", "{\"inheritsFrom\":\"b\"}");
        writeVersion("b", "{\"inheritsFrom\":\"a\"}");
        write(new File(versions, "a/a.jar"), "jar");
        write(new File(versions, "b/b.jar"), "jar");
        expectFailure("a", "Circular version inheritance");
    }

    @Test public void requiresClientJarAndReportsCorruption() throws Exception {
        writeVersion("client", "{\"downloads\":{\"client\":{\"sha1\":" + quote(sha1("good")) + "}}}");
        expectFailure("client", "client JAR");
        write(new File(versions, "client/client.jar"), "bad");
        expectFailure("client", "corrupted (SHA-1 mismatch)");
        write(new File(versions, "client/client.jar"), "good");
        validator().validate("client");
    }

    @Test public void requiresDeclaredLibraryArtifactAndSkipsBundledAndNativeOnly() throws Exception {
        String metadata = "{\"libraries\":["
                + "{\"name\":\"org.lwjgl:lwjgl:3.3.3\",\"downloads\":{\"artifact\":{\"path\":\"org/lwjgl/lwjgl/3.3.3/lwjgl-3.3.3.jar\"}}},"
                + "{\"name\":\"test:natives:1.0\",\"downloads\":{\"classifiers\":{}}},"
                + "{\"name\":\"example:required:1.0\",\"downloads\":{\"artifact\":{\"path\":\"example/required/1.0/required-1.0.jar\",\"sha1\":" + quote(sha1("library")) + "}}}]}";
        writeVersion("libraries", metadata);
        write(new File(versions, "libraries/libraries.jar"), "jar");
        expectFailure("libraries", "Required library example:required:1.0");
        write(new File(libraries, "example/required/1.0/required-1.0.jar"), "corrupt");
        expectFailure("libraries", "corrupted (SHA-1 mismatch)");
        write(new File(libraries, "example/required/1.0/required-1.0.jar"), "library");
        validator().validate("libraries");
    }

    @Test public void validatesAssetIndexAndObjectLocationsAndHashes() throws Exception {
        String hash = sha1("asset");
        writeVersion("assets-version", "{\"assets\":\"test\",\"assetIndex\":{\"id\":\"test\"}}");
        write(new File(versions, "assets-version/assets-version.jar"), "jar");
        write(new File(assets, "indexes/test.json"), "{\"objects\":{\"sample\":{\"hash\":\"" + hash + "\"}}}");
        expectFailure("assets-version", "Asset object sample");
        write(new File(assets, "objects/" + hash.substring(0, 2) + "/" + hash), "broken");
        expectFailure("assets-version", "corrupted (SHA-1 mismatch)");
        write(new File(assets, "objects/" + hash.substring(0, 2) + "/" + hash), "asset");
        validator().validate("assets-version");
    }

    @Test public void reportsCorruptAssetIndexAndRejectsInvalidIndexMetadata() throws Exception {
        writeVersion("bad-index", "{\"assets\":\"bad\",\"assetIndex\":{\"id\":\"bad\",\"sha1\":" + quote(sha1("expected")) + "}}");
        write(new File(versions, "bad-index/bad-index.jar"), "jar");
        write(new File(assets, "indexes/bad.json"), "{\"objects\":{}}");
        expectFailure("bad-index", "Asset index bad is corrupted");
        writeVersion("invalid-index", "{\"assetIndex\":[]}");
        write(new File(versions, "invalid-index/invalid-index.jar"), "jar");
        expectFailure("invalid-index", "asset index metadata");
    }

    @Test public void supportsVirtualAndLegacyResourceAssetLocations() throws Exception {
        String hash = sha1("asset");
        writeVersion("virtual", "{\"assets\":\"virtual\",\"assetIndex\":{\"id\":\"virtual\"}}");
        write(new File(versions, "virtual/virtual.jar"), "jar");
        write(new File(assets, "indexes/virtual.json"), "{\"virtual\":true,\"objects\":{\"sample\":{\"hash\":\"" + hash + "\"}}}");
        write(new File(assets, "sample"), "asset");
        validator().validate("virtual");

        writeVersion("legacy", "{\"assets\":\"legacy\",\"assetIndex\":{\"id\":\"legacy\"}}");
        write(new File(versions, "legacy/legacy.jar"), "jar");
        write(new File(assets, "indexes/legacy.json"), "{\"map_to_resources\":true,\"objects\":{\"sample\":{\"hash\":\"" + hash + "\"}}}");
        write(new File(resources, "sample"), "asset");
        validator().validate("legacy");
    }

    private LocalVersionInstallValidator validator() {
        return new LocalVersionInstallValidator(versions, libraries, assets, resources, game, security);
    }

    private void expectFailure(String version, String expected) throws Exception {
        try {
            validator().validate(version);
            fail("Expected validation error containing: " + expected);
        } catch (LocalVersionInstallValidator.ValidationException e) {
            assertTrue("Unexpected error: " + e.getMessage(), e.getMessage().contains(expected));
        }
    }

    private void writeVersion(String id, String json) throws IOException {
        write(new File(versions, id + "/" + id + ".json"), json);
    }

    private File dir(String name) throws IOException {
        File directory = new File(root, name);
        Files.createDirectories(directory.toPath());
        return directory;
    }

    private static void write(File file, String content) throws IOException {
        Files.createDirectories(file.getParentFile().toPath());
        Files.write(file.toPath(), content.getBytes(StandardCharsets.UTF_8));
    }

    private static String sha1(String value) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-1").digest(value.getBytes(StandardCharsets.UTF_8));
        StringBuilder result = new StringBuilder();
        for (byte b : digest) result.append(String.format("%02x", b & 0xff));
        return result.toString();
    }

    private static String quote(String value) { return "\"" + value + "\""; }

    private static void delete(File file) throws IOException {
        if (file == null || !file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) for (File child : children) delete(child);
        Files.deleteIfExists(file.toPath());
    }
}
