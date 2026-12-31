/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or
 * modify it under the terms of the GNU General Public License
 * as published by the Free Software Foundation; either version 2
 * of the License, or (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD; if not, write to the Free Software
 * Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston, MA  02110-1301, USA.
 */
package org.drftpd.rulescheck.master.rules;

import org.drftpd.common.util.GlobPattern;
import org.drftpd.mediainfo.master.AudioLanguageRule;
import org.drftpd.rulescheck.master.rules.MediaCheck.TagMap;
import org.drftpd.rulescheck.master.rules.NameCheck.Charset.Range;
import org.drftpd.rulescheck.master.rules.ParsedName.Anchor;
import org.drftpd.rulescheck.master.rules.RuleFile.Entry;
import org.drftpd.rulescheck.master.rules.RuleSet.Rule;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Reads a rule file. Any error rejects the whole file: a partly loaded rule set would silently pass releases the admin
 * meant to check.
 */
public final class RuleSetLoader {

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final Pattern RULE_ID = Pattern.compile("[A-Za-z0-9._-]{1,32}");
    private static final Pattern WORD_CLASS = Pattern.compile("[A-Za-z0-9_-]{1,32}");
    private static final Pattern NUMBERED = Pattern.compile("(bind|rule)\\.([1-9]\\d{0,5})(?:\\.(.+))?");
    private static final Pattern VOLUME_SIZE = Pattern.compile("(\\d{1,12})(B?)");
    private static final Set<String> COMMON_FIELDS = Set.of("id", "check", "action", "message");

    /** The check types: their parameters and how to make them */
    private static final Map<String, CheckType> CHECK_TYPES = new TreeMap<>(Map.ofEntries(
            type("name.required", (l, r) -> new NameCheck.Required(l.classes(r)), "classes"),
            type("name.unique", (l, r) -> new NameCheck.Unique(l.classes(r)), "classes"),
            type("name.order", (l, r) -> new NameCheck.Order(l.classes(r)), "classes"),
            type("name.unknown", RuleSetLoader::unknown, "allow"),
            type("name.charset", RuleSetLoader::charset, "allowed"),
            type("name.length", (l, r) -> {
                Bounds b = l.bounds(r);
                return new NameCheck.Length(b.min(), b.max());
            }, "min", "max"),
            type("name.group", (l, r) -> new NameCheck.Group(
                    r.fields.containsKey("pattern") ? l.regex(r.required("pattern")) : null), "pattern"),
            type("name.regex", RuleSetLoader::regexCheck, "pattern", "mode"),
            type("pack.count", (l, r) -> {
                Bounds b = l.bounds(r);
                return new PackCheck.Count(l.globs(r, "glob"), b.min(), b.max());
            }, "glob", "min", "max"),
            type("pack.subdir.count", (l, r) -> {
                Bounds b = l.bounds(r);
                return new PackCheck.SubdirCount(l.globs(r, "subdir"), l.globs(r, "glob"), b.min(), b.max());
            }, "subdir", "glob", "min", "max"),
            type("pack.forbidden", (l, r) -> new PackCheck.Forbidden(l.globs(r, "globs")), "globs"),
            type("pack.subdirs", (l, r) -> new PackCheck.Subdirs(l.globs(r, "allowed")), "allowed"),
            type("pack.archive", RuleSetLoader::archive, "glob", "sizes", "max.volumes"),
            type("media.resolution", (l, r) -> new MediaCheck.Resolution(l.tagMap(r, "map", RuleSetLoader::size)),
                    "map"),
            type("media.codec", (l, r) -> new MediaCheck.Codecs(l.tagMap(r, "map", RuleSetLoader::codec)), "map"),
            type("media.hdr", (l, r) -> new MediaCheck.HdrFormat(l.tagMap(r, "map", RuleSetLoader::hdrTag)), "map"),
            type("media.audio", RuleSetLoader::audio, "multi", "map"),
            type("media.framerate", RuleSetLoader::frameRate, "allowed"),
            type("media.bitrate", (l, r) -> new MediaCheck.BitRate(l.number("min", r.required("min"))), "min"),
            type("media.container", (l, r) -> new MediaCheck.Container(l.list("allowed", r.required("allowed"))),
                    "allowed")));

    private static Map.Entry<String, CheckType> type(String name, CheckFactory factory, String... parameters) {
        return Map.entry(name, new CheckType(Set.of(parameters), factory));
    }

    private interface CheckFactory {
        Check create(RuleSetLoader loader, RawRule rule) throws RuleFileException;
    }

    private record CheckType(Set<String> parameters, CheckFactory factory) {
    }

    /** The rule.N.* lines of one rule */
    private final class RawRule {
        final int number;
        final int line;
        final Map<String, Entry> fields = new HashMap<>();

        RawRule(int number, int line) {
            this.number = number;
            this.line = line;
        }

        Entry required(String field) throws RuleFileException {
            return notEmpty("rule." + number + "." + field, fields.get(field), line);
        }
    }

    private final String _file;
    private final RuleLimits _limits;
    private final Vocabulary _vocabulary = new Vocabulary();

    private RuleSetLoader(String file, RuleLimits limits) {
        _file = file;
        _limits = limits;
    }

    /**
     * @param file     the file to read
     * @param fileName its name in error messages
     */
    public static RuleSet load(Path file, String fileName, RuleLimits limits) throws RuleFileException {
        int max = limits.fileKb() * 1024;
        byte[] content;
        try (InputStream in = Files.newInputStream(file)) {
            content = in.readNBytes(max + 1);
        } catch (IOException e) {
            throw new RuleFileException(fileName, 0, "cannot be read (" + e + ")");
        }
        if (content.length > max) {
            throw new RuleFileException(fileName, 0, "larger than limits.file.kb=" + limits.fileKb());
        }
        return parse(content, fileName, limits);
    }

    static RuleSet parse(byte[] content, String fileName, RuleLimits limits) throws RuleFileException {
        return new RuleSetLoader(fileName, limits).build(RuleFile.parse(fileName, content));
    }

    private RuleSet build(Map<String, Entry> entries) throws RuleFileException {
        Entry name = null;
        Entry version = null;
        Entry exempt = null;
        Anchor anchor = Anchor.NONE;
        SortedMap<Integer, Entry> bindings = new TreeMap<>();
        SortedMap<Integer, RawRule> rawRules = new TreeMap<>();

        for (Map.Entry<String, Entry> e : entries.entrySet()) {
            String key = e.getKey();
            Entry entry = e.getValue();
            Matcher numbered = NUMBERED.matcher(key);
            if (key.equals("name")) {
                name = entry;
            } else if (key.equals("version")) {
                version = entry;
            } else if (key.equals("exempt.groups")) {
                exempt = entry;
            } else if (key.equals("anchor")) {
                anchor = option(entry, Anchor.values(), a -> a.name().toLowerCase(Locale.ROOT), "anchor");
            } else if (key.startsWith("vocab.")) {
                String wordClass = key.substring("vocab.".length());
                if (!WORD_CLASS.matcher(wordClass).matches()) {
                    throw error(entry, "invalid vocabulary name '" + wordClass + "'");
                }
                _vocabulary.add(wordClass, vocabularyWords(key, entry));
            } else if (numbered.matches() && numbered.group(1).equals("bind") && numbered.group(3) == null) {
                bindings.put(Integer.valueOf(numbered.group(2)), entry);
            } else if (numbered.matches() && numbered.group(1).equals("rule") && numbered.group(3) != null) {
                rawRules.computeIfAbsent(Integer.valueOf(numbered.group(2)), n -> new RawRule(n, entry.line()))
                        .fields.put(numbered.group(3), entry);
            } else {
                throw error(entry, "unknown key '" + key + "'");
            }
        }

        String setName = identifier("name", name, NAME, 0);
        String setVersion = identifier("version", version, NAME, 0);
        if (bindings.isEmpty()) {
            throw new RuleFileException(_file, 0, "no binding, add bind.1=/SECTION/*");
        }
        List<Pattern> globs = new ArrayList<>();
        for (Map.Entry<Integer, Entry> binding : bindings.entrySet()) {
            globs.add(glob("bind." + binding.getKey(), binding.getValue()));
        }
        if (rawRules.isEmpty()) {
            throw new RuleFileException(_file, 0, "no rules");
        }
        if (rawRules.size() > _limits.rules()) {
            throw new RuleFileException(_file, 0, rawRules.size() + " rules, more than limits.rules=" + _limits.rules());
        }
        List<Rule> rules = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (RawRule raw : rawRules.values()) {
            Rule rule = rule(raw);
            if (!ids.add(rule.id().toLowerCase(Locale.ROOT))) {
                throw error(raw.required("id"), "rule id '" + rule.id() + "' is used twice");
            }
            rules.add(rule);
        }
        return new RuleSet(setName, setVersion, globs, anchor, exemptGroups(exempt), _vocabulary, rules);
    }

    private Rule rule(RawRule raw) throws RuleFileException {
        String prefix = "rule." + raw.number + ".";
        String id = identifier(prefix + "id", raw.fields.get("id"), RULE_ID, raw.line);
        Entry check = raw.required("check");
        if (check.value().startsWith("media.") && !MediaInfoPlugin.isPresent()) {
            throw error(check, "'" + check.value() + "' needs the mediainfo plugin, which is not installed");
        }
        CheckType type = CHECK_TYPES.get(check.value());
        if (type == null) {
            throw error(check, "unknown check '" + check.value() + "', this version has "
                    + String.join(", ", CHECK_TYPES.keySet()));
        }
        for (Map.Entry<String, Entry> field : raw.fields.entrySet()) {
            if (!COMMON_FIELDS.contains(field.getKey()) && !type.parameters().contains(field.getKey())) {
                throw error(field.getValue(), "unknown key '" + prefix + field.getKey() + "' for " + check.value());
            }
        }
        RuleAction action = RuleAction.INFO;
        Entry actionEntry = raw.fields.get("action");
        if (actionEntry != null) {
            if (actionEntry.value().equals("nuke") && check.value().equals("media.bitrate")) {
                // mediainfo only knows the bit rate of the sample
                throw error(actionEntry, "action 'nuke' is not possible for media.bitrate, use info or warn");
            }
            action = option(actionEntry, RuleAction.values(), RuleAction::configName, prefix + "action");
        }
        String message = raw.fields.containsKey("message") ? raw.required("message").value() : check.value();
        return new Rule(id, check.value(), action, message, type.factory().create(this, raw));
    }

    private List<String> classes(RawRule rule) throws RuleFileException {
        Entry entry = rule.required("classes");
        List<String> classes = list("classes", entry);
        Set<String> seen = new HashSet<>();
        for (String wordClass : classes) {
            if (!_vocabulary.hasClass(wordClass)) {
                throw error(entry, "there is no vocab." + wordClass);
            }
            if (!seen.add(wordClass)) {
                throw error(entry, "'" + wordClass + "' is listed twice");
            }
        }
        return classes;
    }

    private NameCheck unknown(RawRule rule) throws RuleFileException {
        Set<String> allow = new HashSet<>();
        if (rule.fields.containsKey("allow")) {
            Entry entry = rule.required("allow");
            for (String word : list("allow", entry)) {
                if (word.indexOf('.') >= 0 || word.indexOf('_') >= 0) {
                    throw error(entry, "'" + word + "' contains a separator, put it in a vocabulary");
                }
                allow.add(word.toLowerCase(Locale.ROOT));
            }
        }
        return new NameCheck.Unknown(allow);
    }

    /** Characters and ranges separated by spaces: A-Z a-z 0-9 . _ - */
    private NameCheck charset(RawRule rule) throws RuleFileException {
        Entry entry = rule.required("allowed");
        List<Range> ranges = new ArrayList<>();
        for (String item : entry.value().split("\\s+")) {
            int[] chars = item.codePoints().toArray();
            if (chars.length == 1) {
                ranges.add(new Range(chars[0], chars[0]));
            } else if (chars.length == 3 && chars[1] == '-' && chars[0] <= chars[2]) {
                ranges.add(new Range(chars[0], chars[2]));
            } else {
                throw error(entry, "'" + item + "' is not a character or a range such as A-Z");
            }
        }
        return new NameCheck.Charset(List.copyOf(ranges));
    }

    private record Bounds(int min, int max) {
    }

    private Bounds bounds(RawRule rule) throws RuleFileException {
        if (!rule.fields.containsKey("min") && !rule.fields.containsKey("max")) {
            throw new RuleFileException(_file, rule.line, rule.required("check").value() + " needs min or max");
        }
        int min = rule.fields.containsKey("min") ? number("min", rule.required("min")) : 0;
        int max = rule.fields.containsKey("max") ? number("max", rule.required("max")) : Integer.MAX_VALUE;
        if (min > max) {
            throw error(rule.required("min"), "min is greater than max");
        }
        return new Bounds(min, max);
    }

    /** File name globs separated by spaces */
    private Globs globs(RawRule rule, String field) throws RuleFileException {
        Entry entry = rule.required(field);
        checkLength(entry);
        if (entry.value().indexOf('/') >= 0) {
            throw error(entry, field + " is for names, not for paths: '/' is not allowed");
        }
        List<Pattern> patterns = new ArrayList<>();
        for (String glob : entry.value().split("\\s+")) {
            patterns.add(compileGlob(entry, glob, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE));
        }
        return new Globs(entry.value(), List.copyOf(patterns));
    }

    private PackCheck archive(RawRule rule) throws RuleFileException {
        List<Long> sizes = new ArrayList<>();
        if (rule.fields.containsKey("sizes")) {
            Entry entry = rule.required("sizes");
            for (String size : list("sizes", entry)) {
                Matcher m = VOLUME_SIZE.matcher(size);
                if (!m.matches() || Long.parseLong(m.group(1)) == 0) {
                    throw error(entry, "'" + size + "' is not a size in MiB (50), or in bytes (50000000B)");
                }
                sizes.add(Long.parseLong(m.group(1)) * (m.group(2).isEmpty() ? 1024 * 1024 : 1));
            }
        }
        int max = rule.fields.containsKey("max.volumes") ? number("max.volumes", rule.required("max.volumes"))
                : Integer.MAX_VALUE;
        return new PackCheck.Archive(globs(rule, "glob"), List.copyOf(sizes), max);
    }

    private NameCheck regexCheck(RawRule rule) throws RuleFileException {
        boolean reject = false;
        if (rule.fields.containsKey("mode")) {
            reject = option(rule.required("mode"), new String[]{"match", "reject"}, m -> m, "mode").equals("reject");
        }
        return new NameCheck.Regex(regex(rule.required("pattern")), reject);
    }

    private interface TagValue<T> {
        /** @return null if the text is not valid */
        T parse(String text);
    }

    /** {@code <tag>:<value>, <tag>:<value>} */
    private <T> TagMap<T> tagMap(RawRule rule, String field, TagValue<T> parser) throws RuleFileException {
        Entry entry = rule.required(field);
        Map<String, T> values = new HashMap<>();
        for (String item : list(field, entry)) {
            int colon = item.indexOf(':');
            T value = colon < 0 ? null : parser.parse(item.substring(colon + 1).trim());
            if (value == null) {
                throw error(entry, "'" + item + "' is not valid for " + rule.required("check").value());
            }
            if (values.put(tagKey(entry, item.substring(0, colon)), value) != null) {
                throw error(entry, "'" + item.substring(0, colon) + "' is listed twice");
            }
        }
        return new TagMap<>(Map.copyOf(values));
    }

    private String tagKey(Entry entry, String tag) throws RuleFileException {
        String[] tokens = NameParser.split(tag.trim());
        if (tokens.length == 0) {
            throw error(entry, "a tag is missing");
        }
        if (tokens.length > 1 && !_vocabulary.hasWord(List.of(tokens))) {
            // The name is split at the separators, only a vocabulary keeps the parts together
            throw error(entry, "'" + tag.trim() + "' contains a separator, it must be in a vocabulary too");
        }
        return TagMap.key(tag.trim());
    }

    /** 1920x1080 */
    private static MediaCheck.Size size(String text) {
        Matcher m = Pattern.compile("([1-9]\\d{0,5})x([1-9]\\d{0,5})").matcher(text);
        return m.matches() ? new MediaCheck.Size(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2))) : null;
    }

    /** AVC, or AVC+x264 */
    private static MediaCheck.Codec codec(String text) {
        int plus = text.indexOf('+');
        String format = (plus < 0 ? text : text.substring(0, plus)).trim();
        String library = plus < 0 ? null : text.substring(plus + 1).trim();
        return format.isEmpty() || (library != null && library.isEmpty()) ? null
                : new MediaCheck.Codec(format, library);
    }

    private static MediaCheck.HdrTag hdrTag(String text) {
        return Arrays.stream(MediaCheck.HdrTag.values()).filter(t -> t.configName().equals(text)).findFirst()
                .orElse(null);
    }

    private MediaCheck audio(RawRule rule) throws RuleFileException {
        if (!rule.fields.containsKey("multi") && !rule.fields.containsKey("map")) {
            throw new RuleFileException(_file, rule.line, "media.audio needs multi or map");
        }
        Map<String, Boolean> multi = new HashMap<>();
        if (rule.fields.containsKey("multi")) {
            Entry entry = rule.required("multi");
            for (String tag : list("multi", entry)) {
                multi.put(tagKey(entry, tag), true);
            }
        }
        return new MediaCheck.Audio(new TagMap<>(Map.copyOf(multi)), rule.fields.containsKey("map")
                ? tagMap(rule, "map", AudioLanguageRule::canonical) : new TagMap<>(Map.of()));
    }

    private MediaCheck frameRate(RawRule rule) throws RuleFileException {
        Entry entry = rule.required("allowed");
        List<Double> allowed = new ArrayList<>();
        for (String rate : list("allowed", entry)) {
            if (!rate.matches("\\d{1,3}(\\.\\d{1,3})?")) {
                throw error(entry, "'" + rate + "' is not a frame rate");
            }
            allowed.add(Double.valueOf(rate));
        }
        return new MediaCheck.FrameRate(entry.value(), List.copyOf(allowed));
    }

    private int number(String key, Entry entry) throws RuleFileException {
        if (!entry.value().matches("\\d{1,6}")) {
            throw error(entry, key + " is not a number");
        }
        return Integer.parseInt(entry.value());
    }

    private Pattern regex(Entry entry) throws RuleFileException {
        checkLength(entry);
        try {
            return Pattern.compile(entry.value());
        } catch (PatternSyntaxException e) {
            throw error(entry, "invalid regular expression: " + e.getDescription());
        }
    }

    private Pattern glob(String key, Entry entry) throws RuleFileException {
        notEmpty(key, entry, 0);
        checkLength(entry);
        if (!entry.value().startsWith("/")) {
            throw error(entry, key + " must start with '/'");
        }
        return compileGlob(entry, entry.value(), 0);
    }

    private Pattern compileGlob(Entry entry, String glob, int flags) throws RuleFileException {
        try {
            return GlobPattern.compile(glob, flags);
        } catch (PatternSyntaxException e) {
            throw error(entry, "invalid glob: " + e.getDescription());
        }
    }

    private void checkLength(Entry entry) throws RuleFileException {
        if (entry.value().length() > _limits.regexLength()) {
            throw error(entry, "pattern longer than limits.regex.length=" + _limits.regexLength());
        }
    }

    private List<String> vocabularyWords(String key, Entry entry) throws RuleFileException {
        List<String> words = list(key, notEmpty(key, entry, 0));
        for (String word : words) {
            if (NameParser.split(word).length == 0) {
                throw error(entry, "'" + word + "' has only separators");
            }
        }
        return words;
    }

    private Set<String> exemptGroups(Entry entry) throws RuleFileException {
        Set<String> groups = new HashSet<>();
        if (entry != null && !entry.value().isEmpty()) {
            list("exempt.groups", entry).forEach(g -> groups.add(g.toLowerCase(Locale.ROOT)));
        }
        return groups;
    }

    private List<String> list(String key, Entry entry) throws RuleFileException {
        List<String> items = new ArrayList<>();
        for (String item : entry.value().split(",", -1)) {
            if (item.isBlank()) {
                throw error(entry, key + " has an empty item");
            }
            items.add(item.trim());
        }
        return List.copyOf(items);
    }

    private String identifier(String key, Entry entry, Pattern allowed, int line) throws RuleFileException {
        if (!allowed.matcher(notEmpty(key, entry, line).value()).matches()) {
            throw error(entry, key + " can only have letters, digits, '.', '_' and '-', and must not be too long");
        }
        return entry.value();
    }

    private Entry notEmpty(String key, Entry entry, int line) throws RuleFileException {
        if (entry == null) {
            throw new RuleFileException(_file, line, key + " is missing");
        }
        if (entry.value().isEmpty()) {
            throw error(entry, key + " is empty");
        }
        return entry;
    }

    private <T> T option(Entry entry, T[] options, Function<T, String> name, String key) throws RuleFileException {
        for (T option : options) {
            if (name.apply(option).equals(entry.value())) {
                return option;
            }
        }
        throw error(entry, "unknown " + key + " '" + entry.value() + "', expected "
                + String.join(", ", Arrays.stream(options).map(name).toList()));
    }

    private RuleFileException error(Entry entry, String problem) {
        return new RuleFileException(_file, entry.line(), problem);
    }
}
