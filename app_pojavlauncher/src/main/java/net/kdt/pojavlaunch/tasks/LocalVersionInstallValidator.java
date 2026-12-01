package net.kdt.pojavlaunch.tasks;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Read-only validation of an installed version; this class never performs network or UI work. */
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

    public void validate(String requestedVersionId) throws ValidationException {
        requireSafeId(requestedVersionId, "requested version");
        Set<String> visited = new HashSet<>();
        String currentId = requestedVersionId;
        String inheritedBy = null;
        StringBuilder chain = new StringBuilder();

        while (true) {
            if (!visited.add(currentId)) {
                throw new ValidationException("Circular version inheritance detected: "
                        + chain.append(" -> ").append(currentId) + ".");
            }
            if (chain.length() > 0) chain.append(" -> ");
            chain.append(currentId);

            JsonObject metadata = readMetadata(currentId, inheritedBy);
            validateClientJar(currentId, metadata);
            validateLibraries(metadata, currentId);
            validateAssets(metadata, currentId);
            validateLogging(metadata, currentId);

            String parentId = optionalString(metadata, "inheritsFrom");
            JsonElement parent = metadata.get("inheritsFrom");
            if (parent != null && !parent.isJsonNull() && parentId == null) {
                throw new ValidationException("The inheritsFrom value in " + currentId + " is invalid.");
            }
            if (parentId == null || parentId.trim().isEmpty()) return;
            requireSafeId(parentId, "inheritsFrom in " + currentId);
            inheritedBy = currentId;
            currentId = parentId;
        }
    }

    private JsonObject readMetadata(String versionId, String inheritedBy) throws ValidationException {
        File jsonFile = child(versionsDirectory, versionId + File.separator + versionId + ".json",
                "version metadata path");
        String description = inheritedBy == null
                ? "Minecraft version " + versionId
                : "Minecraft version " + versionId + " required by " + inheritedBy;
        if (!jsonFile.isFile()) throw missingFile(description + " metadata is missing");
        if (!jsonFile.canRead()) throw new ValidationException(description + " metadata cannot be read.");
        if (jsonFile.length() == 0) throw new ValidationException(description + " metadata is empty.");
        try {
            JsonElement parsed = new JsonParser().parse(readUtf8(jsonFile));
            if (parsed == null || !parsed.isJsonObject()) {
                throw new ValidationException(description + " metadata is not a JSON object.");
            }
            return parsed.getAsJsonObject();
        } catch (IOException | JsonParseException | IllegalStateException e) {
            throw new ValidationException(description + " metadata is invalid or unreadable.", e);
        }
    }

    private void validateClientJar(String versionId, JsonObject metadata) throws ValidationException {
        File jar = child(versionsDirectory, versionId + File.separator + versionId + ".jar",
                "client JAR path");
        requireNonEmptyFile(jar, "Minecraft client JAR for " + versionId);
        JsonObject downloads = objectOrNull(metadata.get("downloads"));
        JsonObject client = downloads == null ? null : objectOrNull(downloads.get("client"));
        verifyDeclaredSha1(jar, optionalString(client, "sha1"), "Minecraft client JAR for " + versionId);
    }

    private void validateLibraries(JsonObject metadata, String versionId) throws ValidationException {
        JsonElement librariesElement = metadata.get("libraries");
        if (librariesElement == null || librariesElement.isJsonNull()) return;
        if (!librariesElement.isJsonArray()) {
            throw new ValidationException("The libraries list for " + versionId + " is invalid.");
        }
        for (JsonElement libraryElement : librariesElement.getAsJsonArray()) {
            if (libraryElement == null || !libraryElement.isJsonObject()) {
                throw new ValidationException("The libraries list for " + versionId + " contains an invalid entry.");
            }
            JsonObject library = libraryElement.getAsJsonObject();
            String name = optionalString(library, "name");
            if (name == null || name.trim().isEmpty()) {
                throw new ValidationException("A required library in " + versionId + " has no valid name.");
            }
            if (name.startsWith("org.lwjgl")) continue; // Bundled by this launcher.

            JsonObject downloads = objectOrNull(library.get("downloads"));
            if (downloads == null) continue; // Legacy fallback downloads may be optional in this launcher.
            JsonElement artifactElement = downloads.get("artifact");
            if (artifactElement == null || artifactElement.isJsonNull()) continue; // Natives-only entry.
            JsonObject artifact = objectOrNull(artifactElement);
            if (artifact == null) {
                throw new ValidationException("Required library " + name + " has invalid artifact metadata.");
            }

            String artifactPath = optionalString(artifact, "path");
            if (artifactPath == null || artifactPath.isEmpty()) artifactPath = libraryPathFromName(name);
            File libraryFile = child(librariesDirectory, artifactPath,
                    "library artifact path in " + versionId);
            requireNonEmptyFile(libraryFile, "Required library " + name);
            verifyDeclaredSha1(libraryFile, optionalString(artifact, "sha1"), "Required library " + name);
        }
    }

    private void validateAssets(JsonObject metadata, String versionId) throws ValidationException {
        JsonElement assetIndexElement = metadata.get("assetIndex");
        if (assetIndexElement == null || assetIndexElement.isJsonNull()) return;
        JsonObject assetIndex = objectOrNull(assetIndexElement);
        if (assetIndex == null) {
            throw new ValidationException("The asset index metadata for " + versionId + " is invalid.");
        }
        String assetVersion = optionalString(metadata, "assets");
        if (assetVersion == null || assetVersion.isEmpty()) assetVersion = optionalString(assetIndex, "id");
        if (assetVersion == null || assetVersion.isEmpty()) {
            throw new ValidationException("The asset index identifier for " + versionId + " is missing.");
        }
        requireSafeId(assetVersion, "asset index identifier for " + versionId);
        File indexFile = child(assetsDirectory, "indexes" + File.separator + assetVersion + ".json",
                "asset index path");
        requireNonEmptyFile(indexFile, "Asset index " + assetVersion + " for " + versionId);
        verifyDeclaredSha1(indexFile, optionalString(assetIndex, "sha1"), "Asset index " + assetVersion);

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
        if (objects == null) throw new ValidationException("Asset index " + assetVersion + " has no objects map.");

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
                File baseDirectory = mapToResources ? resourcesDirectory : assetsDirectory;
                assetFile = child(baseDirectory, objectEntry.getKey(), "asset name");
            } else {
                assetFile = child(assetsDirectory, "objects" + File.separator + hash.substring(0, 2)
                        + File.separator + hash, "asset object path");
            }
            requireNonEmptyFile(assetFile, "Asset object " + objectEntry.getKey() + " (" + hash
                    + ") for " + versionId);
            verifyDeclaredSha1(assetFile, hash, "Asset object " + objectEntry.getKey());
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
            throw missingFile("Required logging configuration " + id + " for " + versionId + " is missing");
        }
    }

    private File child(File root, String relativePath, String description) throws ValidationException {
        if (root == null || relativePath == null || relativePath.isEmpty()) {
            throw new ValidationException("Invalid " + description + ".");
        }
        try {
            File canonicalRoot = root.getCanonicalFile();
            File candidate = new File(canonicalRoot, relativePath).getCanonicalFile();
            if (!candidate.toPath().startsWith(canonicalRoot.toPath())) {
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
            throw missingFile(description + " is missing, unreadable, or empty");
        }
    }

    private static void verifyDeclaredSha1(File file, String expected, String description)
            throws ValidationException {
        if (expected == null || expected.isEmpty()) return;
        if (!SHA1_PATTERN.matcher(expected).matches()) {
            throw new ValidationException(description + " has an invalid SHA-1 in its metadata.");
        }
        try (InputStream input = new FileInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count);
            String actual = toHex(digest.digest());
            if (!expected.equalsIgnoreCase(actual)) {
                throw new ValidationException(description + " is corrupted (SHA-1 mismatch).");
            }
        } catch (IOException e) {
            throw new ValidationException(description + " cannot be read.", e);
        } catch (NoSuchAlgorithmException e) {
            throw new ValidationException("SHA-1 verification is unavailable.", e);
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) result.append(String.format("%02x", value & 0xff));
        return result.toString();
    }

    private static ValidationException missingFile(String message) {
        return new ValidationException(message
                + ". Local Accounts can launch installed files only; install or repair this version through the launcher's authorized account flow.");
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
        ValidationException(String message) { super(message); }
        ValidationException(String message, Throwable cause) { super(message, cause); }
    }
}
