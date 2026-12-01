package net.kdt.pojavlaunch.tasks;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonParseException;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Read-only validation of an already-installed Minecraft version. This class deliberately has no
 * Activity or network dependencies: local/offline launches must never repair files by downloading.
 */
public final class LocalVersionInstallValidator {
    private static final Pattern SHA1_PATTERN = Pattern.compile("[0-9a-fA-F]{40}");

    private final File versionsDirectory;
    private final File librariesDirectory;
    private final File assetsDirectory;
    private final File resourcesDirectory;
    private final File gameDirectory;
    private final File securityDirectory;

    public LocalVersionInstallValidator(File versionsDirectory, File librariesDirectory,
                                        File assetsDirectory, File resourcesDirectory,
                                        File gameDirectory, File securityDirectory) {
        this.versionsDirectory = versionsDirectory;
        this.librariesDirectory = librariesDirectory;
        this.assetsDirectory = assetsDirectory;
        this.resourcesDirectory = resourcesDirectory;
        this.gameDirectory = gameDirectory;
        this.securityDirectory = securityDirectory;
    }

    /** Validate all launch-critical files described by the installed version metadata. */
    public void validate(String requestedVersionId) throws ValidationException {
        requireSafeId(requestedVersionId, "requested version");
        Set<String> visited = new HashSet<>();
        String currentId = requestedVersionId;
        String inheritedBy = null;

        while (true) {
            requireSafeId(currentId, "version");
            if (!visited.add(currentId)) {
                throw new ValidationException("Circular version inheritance detected: "
                        + String.join(" -> ", visited) + " -> " + currentId + ".");
            }

            JsonObject metadata = readMetadata(currentId, inheritedBy);
            validateClientJar(currentId);
            validateLibraries(metadata, currentId);
            validateAssets(metadata, currentId);
            validateLogging(metadata, currentId);

            String parentId = optionalString(metadata, "inheritsFrom");
            if (parentId == null || parentId.trim().isEmpty()) return;
            requireSafeId(parentId, "inheritsFrom in " + currentId);
            inheritedBy = currentId;
            currentId = parentId;
        }
    }

    private JsonObject readMetadata(String versionId, String inheritedBy) throws ValidationException {
        File jsonFile = child(versionsDirectory, versionId + File.separator + versionId + ".json",
                "version metadata path");
        String reason = inheritedBy == null
                ? "Minecraft version " + versionId
                : "Minecraft version " + versionId + " required by " + inheritedBy;
        if (!jsonFile.isFile()) {
            throw missingFile(reason + " metadata is missing", true);
        }
        if (!jsonFile.canRead()) {
            throw new ValidationException(reason + " metadata cannot be read.");
        }
        if (jsonFile.length() == 0) {
            throw new ValidationException(reason + " metadata is empty.");
        }

        try {
            String content = readUtf8(jsonFile);
            JsonElement parsed = new JsonParser().parse(content);
            if (parsed == null || !parsed.isJsonObject()) {
                throw new ValidationException(reason + " metadata is not a JSON object.");
            }
            return parsed.getAsJsonObject();
        } catch (IOException | JsonParseException | IllegalStateException e) {
            throw new ValidationException(reason + " metadata is invalid or unreadable.", e);
        }
    }

    private void validateClientJar(String versionId) throws ValidationException {
        File jar = child(versionsDirectory, versionId + File.separator + versionId + ".jar",
                "client JAR path");
        requireNonEmptyFile(jar, "Minecraft client JAR for " + versionId);
    }

    private void validateLibraries(JsonObject metadata, String versionId) throws ValidationException {
        JsonElement librariesElement = metadata.get("libraries");
        if (librariesElement == null || librariesElement.isJsonNull()) return;
        if (!librariesElement.isJsonArray()) {
            throw new ValidationException("The libraries list for " + versionId + " is invalid.");
        }

        for (JsonElement libraryElement : librariesElement.getAsJsonArray()) {
            if (libraryElement == null || !libraryElement.isJsonObject()) continue;
            JsonObject library = libraryElement.getAsJsonObject();
            String name = optionalString(library, "name");
            if (name == null || name.trim().isEmpty()) continue;

            // MinecraftDownloader.scheduleLibraryDownloads() intentionally uses bundled LWJGL.
            if (name.startsWith("org.lwjgl")) continue;

            JsonObject downloads = objectOrNull(library.get("downloads"));
            if (downloads != null) {
                JsonObject artifact = objectOrNull(downloads.get("artifact"));
                // The downloader treats downloads-without-artifact entries as natives-only and skips
                // them. Do not make those optional entries block local launch.
                if (artifact == null) continue;
                String artifactPath = optionalString(artifact, "path");
                if (artifactPath == null || artifactPath.isEmpty()) artifactPath = libraryPathFromName(name);
                File libraryFile = child(librariesDirectory, artifactPath,
                        "library artifact path in " + versionId);
                requireNonEmptyFile(libraryFile, "Required library " + name);
            }
            // With no downloads/artifact section, MinecraftDownloader marks the legacy fallback
            // repository download as skippable. Preserve that behavior for local validation.
        }
    }

    private void validateAssets(JsonObject metadata, String versionId) throws ValidationException {
        JsonObject assetIndex = objectOrNull(metadata.get("assetIndex"));
        if (assetIndex == null) return; // Old metadata may rely on legacy assets without an index.
        String assetVersion = optionalString(metadata, "assets");
        if (assetVersion == null || assetVersion.isEmpty()) assetVersion = optionalString(assetIndex, "id");
        if (assetVersion == null || assetVersion.isEmpty()) {
            throw new ValidationException("The asset index identifier for " + versionId + " is missing.");
        }
        requireSafeId(assetVersion, "asset index identifier for " + versionId);

        File indexFile = child(assetsDirectory, "indexes" + File.separator + assetVersion + ".json",
                "asset index path");
        if (!indexFile.isFile() || !indexFile.canRead() || indexFile.length() == 0) {
            throw missingFile("Asset index " + assetVersion + " for " + versionId + " is missing or empty", true);
        }

        JsonObject index;
        try {
            JsonElement parsed = new JsonParser().parse(readUtf8(indexFile));
            if (parsed == null || !parsed.isJsonObject()) {
                throw new ValidationException("Asset index " + assetVersion + " is not a JSON object.");
            }
            index = parsed.getAsJsonObject();
        } catch (IOException | JsonParseException | IllegalStateException e) {
            throw new ValidationException("Asset index " + assetVersion + " is invalid or unreadable.", e);
        }

        JsonObject objects = objectOrNull(index.get("objects"));
        if (objects == null) return;
        boolean virtual = booleanValue(index, "virtual");
        boolean mapToResources = booleanValue(index, "map_to_resources");
        for (Map.Entry<String, JsonElement> objectEntry : objects.entrySet()) {
            JsonObject asset = objectOrNull(objectEntry.getValue());
            if (asset == null) {
                throw new ValidationException("Asset index " + assetVersion
                        + " contains invalid entry " + objectEntry.getKey() + ".");
            }
            String hash = optionalString(asset, "hash");
            if (hash == null || !SHA1_PATTERN.matcher(hash).matches()) {
                throw new ValidationException("Asset index " + assetVersion + " contains an invalid hash for "
                        + objectEntry.getKey() + ".");
            }

            File assetFile;
            if (virtual || mapToResources) {
                String basePath = mapToResources ? "" : "";
                File baseDirectory = mapToResources ? resourcesDirectory : assetsDirectory;
                assetFile = child(baseDirectory, objectEntry.getKey(), "asset name");
            } else {
                String relativePath = "objects" + File.separator + hash.substring(0, 2)
                        + File.separator + hash;
                assetFile = child(assetsDirectory, relativePath, "asset object path");
            }
            if (!assetFile.isFile()) {
                throw missingFile("Asset object " + objectEntry.getKey() + " (" + hash
                        + ") is missing for " + versionId, true);
            }
        }
    }

    private void validateLogging(JsonObject metadata, String versionId) throws ValidationException {
        JsonObject logging = objectOrNull(metadata.get("logging"));
        JsonObject client = logging == null ? null : objectOrNull(logging.get("client"));
        JsonObject file = client == null ? null : objectOrNull(client.get("file"));
        if (file == null) return;
        String id = optionalString(file, "id");
        if (id == null || id.isEmpty()) return;
        File internalPatch = child(securityDirectory,
                id.replace("client", "log4j-rce-patch"), "logging patch path");
        File loggingFile = child(gameDirectory, id, "logging configuration path");
        if (!internalPatch.isFile() && !loggingFile.isFile()) {
            throw missingFile("Required logging configuration " + id + " for " + versionId
                    + " is missing", true);
        }
    }

    private File child(File root, String relativePath, String description) throws ValidationException {
        if (root == null || relativePath == null || relativePath.isEmpty()) {
            throw new ValidationException("Invalid " + description + ".");
        }
        try {
            File canonicalRoot = root.getCanonicalFile();
            File candidate = new File(canonicalRoot, relativePath).getCanonicalFile();
            String rootPath = canonicalRoot.getPath();
            if (!candidate.getPath().startsWith(rootPath + File.separator)) {
                throw new ValidationException("Unsafe " + description + ": " + relativePath + ".");
            }
            return candidate;
        } catch (IOException e) {
            throw new ValidationException("Cannot resolve " + description + ".", e);
        }
    }

    private static void requireSafeId(String value, String description) throws ValidationException {
        if (value == null || value.isEmpty() || value.equals(".") || value.equals("..")
                || value.contains("/") || value.contains("\\") || value.indexOf('\0') >= 0) {
            throw new ValidationException("Unsafe " + description + ": " + value + ".");
        }
    }

    private static String libraryPathFromName(String name) throws ValidationException {
        String[] parts = name.split(":", -1);
        if (parts.length < 3 || parts.length > 4 || parts[0].isEmpty() || parts[1].isEmpty()
                || parts[2].isEmpty()) {
            throw new ValidationException("Library has an invalid Maven coordinate: " + name + ".");
        }
        StringBuilder path = new StringBuilder(parts[0].replace('.', '/'))
                .append('/').append(parts[1]).append('/').append(parts[2]).append('/')
                .append(parts[1]).append('-').append(parts[2]);
        if (parts.length == 4 && !parts[3].isEmpty()) path.append('-').append(parts[3]);
        return path.append(".jar").toString();
    }

    private static void requireNonEmptyFile(File file, String description) throws ValidationException {
        if (!file.isFile() || !file.canRead() || file.length() == 0) {
            throw missingFile(description + " is missing or empty", true);
        }
    }

    private static ValidationException missingFile(String message, boolean installRequired) {
        String suffix = installRequired
                ? ". Local Accounts can launch installed files only; install or repair this version through the launcher's authorized account flow."
                : ".";
        return new ValidationException(message + suffix);
    }

    private static JsonObject objectOrNull(JsonElement element) {
        return element != null && element.isJsonObject() ? element.getAsJsonObject() : null;
    }

    private static String optionalString(JsonObject object, String key) {
        JsonElement value = object == null ? null : object.get(key);
        if (value == null || value.isJsonNull() || !value.isJsonPrimitive()
                || !value.getAsJsonPrimitive().isString()) return null;
        return value.getAsString();
    }

    private static boolean booleanValue(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean()
                && value.getAsBoolean();
    }

    private static String readUtf8(File file) throws IOException {
        try (InputStream input = new FileInputStream(file);
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            return new String(output.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    public static final class ValidationException extends Exception {
        ValidationException(String message) {
            super(message);
        }

        ValidationException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
