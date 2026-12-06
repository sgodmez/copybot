package com.copybot.engine.pipeline;

import com.copybot.engine.resume.ResumeMode;
import com.copybot.resources.ResourcesEngine;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * The load checks of the sourceCleanup block (spec source cleanup §4, §6), behind
 * {@link PipelineChecks#sourceCleanupRefusal} and {@link PipelineChecks#sourceCleanupWarnings}. The steps are read
 * from their JSON configuration, as the plugins that own them are not known here: file.read / file.write (local),
 * sftp / ftp / s3 read / write (remote). Any other input (MTP...) cannot receive a write and is never refused.
 */
final class SourceCleanupChecks {

    private SourceCleanupChecks() {
    }

    static Optional<String> refusal(PipelineConfig config) {
        SourceCleanupConfig cleanup = config.sourceCleanup();
        if (cleanup == null) {
            return Optional.empty();
        }
        if (cleanup.copiedAfter() != null && !isValid(cleanup.copiedAfter().days())) {
            return Optional.of(ResourcesEngine.getString("sourcecleanup.days.invalid", "copiedAfter",
                    String.valueOf(cleanup.copiedAfter().days())));
        }
        if (cleanup.allAfter() == null) {
            return Optional.empty();
        }
        if (!isValid(cleanup.allAfter().days())) {
            return Optional.of(ResourcesEngine.getString("sourcecleanup.days.invalid", "allAfter",
                    String.valueOf(cleanup.allAfter().days())));
        }
        if (Boolean.TRUE.equals(cleanup.allAfter().untilResumePoint()) && config.resumeMode() == ResumeMode.NONE) {
            // no copy cursor to stop at; without the option, "allAfter" is accepted without bound
            return Optional.of(ResourcesEngine.getString("sourcecleanup.all-after.until-resume-point.no-resume"));
        }
        return outputInsideInput(config);
    }

    static List<String> warnings(PipelineConfig config) {
        SourceCleanupConfig cleanup = config.sourceCleanup();
        List<String> warnings = new ArrayList<>();
        if (cleanup == null || cleanup.copiedAfter() == null && cleanup.allAfter() == null) {
            return warnings;
        }
        if (config.archives() != null && config.archives().isUnfold()) {
            warnings.add(ResourcesEngine.getString("sourcecleanup.warn.archives"));
        }
        if (cleanup.copiedAfter() != null && config.outStep() != null) {
            String verify = verify(config.outStep());
            if (verify != null && !"readBack".equals(verify)) {
                warnings.add(ResourcesEngine.getString("write.warn.delete-without-read-back", verify));
            }
        }
        return warnings;
    }

    private static boolean isValid(Integer days) {
        return days != null && days >= 1;
    }

    /** The "verify" of the output (file.write: "size" when absent), null when this output has none. */
    private static String verify(PipelineStepConfig out) {
        JsonObject config = object(out);
        JsonElement verify = config == null ? null : config.get("verify");
        if (verify != null && verify.isJsonPrimitive()) {
            return verify.getAsString();
        }
        return "file.write".equals(out.action()) ? "size" : null;
    }

    /** Whether the main output of this pipeline deletes the source of each file it copies ({@code deleteSource}). */
    static boolean outputDeletesSource(PipelineConfig config) {
        JsonObject out = config.outStep() == null ? null : object(config.outStep());
        JsonElement delete = out == null ? null : out.get("deleteSource");
        return delete != null && delete.isJsonPrimitive() && delete.getAsJsonPrimitive().isBoolean()
                && delete.getAsBoolean();
    }

    /**
     * The own out patterns of this run (spec own-out-pattern) whose fixed root is inside an input root, or contains
     * it: the same rule as the refusal of the pipeline's outPatterns, with "allAfter" only (none otherwise).
     */
    static OwnPatternRoots ownPatternRoots(PipelineConfig config, Collection<String> patterns) {
        SourceCleanupConfig cleanup = config == null ? null : config.sourceCleanup();
        if (cleanup == null || cleanup.allAfter() == null || config.outStep() == null || patterns.isEmpty()) {
            return OwnPatternRoots.NONE;
        }
        List<Place> inputs = inputPlaces(config);
        Map<String, OwnPatternRoots.Root> inside = new LinkedHashMap<>();
        for (String pattern : new LinkedHashSet<>(patterns)) {
            Place output = outputPlace(config.outStep(), pattern);
            if (output == null) {
                continue;
            }
            for (Place input : inputs) {
                if (output.overlaps(input)) {
                    inside.put(pattern, new OwnPatternRoots.Root(output, input.display()));
                    break;
                }
            }
        }
        return inside.isEmpty() ? OwnPatternRoots.NONE : new OwnPatternRoots(inside);
    }

    private static List<Place> inputPlaces(PipelineConfig config) {
        List<Place> inputs = new ArrayList<>();
        for (PipelineStepConfig in : nullToEmpty(config.inSteps())) {
            Place place = inputPlace(in);
            if (place != null) {
                inputs.add(place);
            }
        }
        return inputs;
    }

    private static Optional<String> outputInsideInput(PipelineConfig config) {
        List<Place> inputs = inputPlaces(config);
        if (inputs.isEmpty()) {
            return Optional.empty();
        }
        List<PipelineStepConfig> outs = new ArrayList<>();
        if (config.outStep() != null) {
            outs.add(config.outStep());
        }
        config.secondaryOutputs().stream().map(SecondaryOutputConfig::outStep).filter(Objects::nonNull)
                .forEach(outs::add);
        for (PipelineStepConfig out : outs) {
            Place output = outputPlace(out);
            if (output == null) {
                continue;
            }
            for (Place input : inputs) {
                if (output.overlaps(input)) {
                    return Optional.of(ResourcesEngine.getString("sourcecleanup.all-after.output-inside-input",
                            output.display(), input.display()));
                }
            }
        }
        return Optional.empty();
    }

    private static List<PipelineStepConfig> nullToEmpty(List<PipelineStepConfig> steps) {
        return steps == null ? List.of() : steps;
    }

    private static JsonObject object(PipelineStepConfig step) {
        return step.actionConfig() != null && step.actionConfig().isJsonObject()
                ? step.actionConfig().getAsJsonObject() : null;
    }

    private static String string(JsonObject object, String member) {
        JsonElement value = object == null ? null : object.get(member);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : null;
    }

    private static Place inputPlace(PipelineStepConfig in) {
        JsonObject config = object(in);
        String action = in.action() == null ? "" : in.action();
        if (action.equals("file.read")) {
            String path = string(config, "path");
            return path == null ? null : Place.of("file", "", path);
        }
        return remote(action, "read", config, string(config, "folder"));
    }

    /** The fixed root of the output: what the pattern says before its first '{', up to the last separator. */
    private static Place outputPlace(PipelineStepConfig out) {
        return outputPlace(out, string(object(out), "outPattern"));
    }

    /** The fixed root of this pattern written by this output (its own outPattern, or an item's own pattern). */
    private static Place outputPlace(PipelineStepConfig out, String pattern) {
        JsonObject config = object(out);
        if (pattern == null) {
            return null;
        }
        int brace = pattern.indexOf('{');
        String root = pattern;
        if (brace >= 0) {
            String before = pattern.substring(0, brace);
            root = before.substring(0, Math.max(before.lastIndexOf('/'), before.lastIndexOf('\\')) + 1);
        }
        String action = out.action() == null ? "" : out.action();
        if (action.equals("file.write")) {
            return Place.of("file", "", root);
        }
        return remote(action, "write", config, root);
    }

    /** A remote place: protocol + server (host, or endpoint and bucket) and path; null for any other action. */
    private static Place remote(String action, String direction, JsonObject config, String path) {
        int dot = action.indexOf('.');
        if (dot <= 0 || !action.substring(dot + 1).equals(direction)) {
            return null;
        }
        String protocol = action.substring(0, dot);
        String server;
        switch (protocol) {
            case "sftp", "ftp" -> server = string(config, "host");
            case "s3" -> server = string(config, "endpoint") + "/" + string(config, "bucket");
            default -> {
                return null;
            }
        }
        return server == null ? null : Place.of(protocol, server.toLowerCase(Locale.ROOT), path == null ? "" : path);
    }

    /** Where files are: a scope (local, or protocol and server) and the normalized segments of the path. */
    record Place(String scope, List<String> segments, boolean ignoreCase, String shown) {

        static Place of(String protocol, String server, String path) {
            boolean local = protocol.equals("file");
            String text = path.replace('\\', '/');
            if (local && !isAbsolute(text)) {
                try {
                    text = Path.of(path.isEmpty() ? "." : path).toAbsolutePath().toString().replace('\\', '/');
                } catch (InvalidPathException e) {
                    // keep the text as written
                }
            }
            boolean unc = local && text.startsWith("//");
            List<String> segments = new ArrayList<>();
            for (String part : text.split("/+")) {
                if (part.isEmpty() || part.equals(".")) {
                    continue;
                }
                if (part.equals("..")) {
                    if (!segments.isEmpty()) {
                        segments.removeLast();
                    }
                    continue;
                }
                segments.add(part);
            }
            boolean windows = local && (unc || text.length() >= 2 && text.charAt(1) == ':');
            String scope = local ? "file" : protocol + "://" + server;
            return new Place(scope + (unc ? "//" : ""), List.copyOf(segments), windows,
                    local ? path : protocol + "://" + server + "/" + String.join("/", segments));
        }

        private static boolean isAbsolute(String text) {
            return text.startsWith("/") || text.length() >= 2 && text.charAt(1) == ':';
        }

        String display() {
            return shown;
        }

        /**
         * Whether this source location is this place or inside it: a local path, or {@code protocol://host/path} as the
         * remote inputs show it ({@code CleanupRules.location}). For s3 the place is scoped by endpoint and bucket, a
         * location by its bucket only: the bucket alone is compared (in doubt, inside).
         */
        boolean holds(String location) {
            int scheme = location.indexOf("://");
            if (scope.startsWith("file")) {
                if (scheme >= 0) {
                    return false;
                }
                Place source = Place.of("file", "", location);
                return source.scope.equals(scope) && source.startsWith(this);
            }
            if (scheme <= 0) {
                return false;
            }
            String protocol = location.substring(0, scheme);
            String rest = location.substring(scheme + 3);
            int slash = rest.indexOf('/');
            String host = (slash < 0 ? rest : rest.substring(0, slash)).toLowerCase(Locale.ROOT);
            boolean sameServer = scope.equals(protocol + "://" + host)
                    || protocol.equals("s3") && scope.startsWith("s3://") && scope.endsWith("/" + host);
            return sameServer && Place.of(protocol, host, slash < 0 ? "" : rest.substring(slash)).startsWith(this);
        }

        /** One is the other, or inside it. */
        boolean overlaps(Place other) {
            return scope.equals(other.scope) && (startsWith(other) || other.startsWith(this));
        }

        private boolean startsWith(Place other) {
            if (other.segments.size() > segments.size()) {
                return false;
            }
            for (int i = 0; i < other.segments.size(); i++) {
                String a = segments.get(i);
                String b = other.segments.get(i);
                if (!(ignoreCase || other.ignoreCase ? a.equalsIgnoreCase(b) : a.equals(b))) {
                    return false;
                }
            }
            return true;
        }
    }
}
