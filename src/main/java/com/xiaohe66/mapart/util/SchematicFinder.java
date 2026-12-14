package com.xiaohe66.mapart.util;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Resolves the schematic list out of the {@code mapart schematics} setting.
 *
 * <p>Supports comma separated names and {@code *} wildcards, e.g.
 * {@code myart_*,other_map}. Names are returned without the {@code .litematic} extension,
 * sorted "naturally" so that {@code x_1_2} comes before {@code x_1_10}.</p>
 */
public final class SchematicFinder {

    private SchematicFinder() {
    }

    /** all .litematic files of the folder, natural sorted, without extension */
    public static List<String> list(String dir) {
        Path path = Paths.get(dir);
        if (!Files.isDirectory(path)) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        try (Stream<Path> stream = Files.list(path)) {
            for (Path entry : stream.toList()) {
                if (Files.isRegularFile(entry) && entry.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".litematic")) {
                    String n = entry.getFileName().toString();
                    names.add(n.substring(0, n.length() - 10));
                } else if (Files.isDirectory(entry) && !entry.getFileName().toString().endsWith("-over")) {
                    try (Stream<Path> files = Files.list(entry)) {
                        files.filter(Files::isRegularFile).forEach(file -> {
                            String n = file.getFileName().toString();
                            if (n.toLowerCase(Locale.ROOT).endsWith(".litematic"))
                                names.add(entry.getFileName() + "/" + n.substring(0, n.length() - 10));
                        });
                    }
                }
            }
            names.sort(NATURAL);
        } catch (IOException e) {
            return List.of();
        }
        return names;
    }

    /**
     * @return the resolved names in print order; {@code unresolved} gets the tokens that matched
     *         no file (used for a warning)
     */
    public static List<String> resolve(String dir, String spec, List<String> unresolved) {
        List<String> all = list(dir);
        Set<String> result = new LinkedHashSet<>();
        if (spec == null || spec.isBlank()) {
            return new ArrayList<>(result);
        }
        for (String rawToken : spec.split(",")) {
            String token = rawToken.trim();
            if (token.isEmpty()) {
                continue;
            }
            if (token.endsWith(".litematic")) {
                token = token.substring(0, token.length() - ".litematic".length());
            }
            if (token.indexOf('*') < 0 && token.indexOf('?') < 0) {
                if (all.contains(token)) {
                    result.add(token);
                } else {
                    String prefix = token + "/";
                    List<String> matches = all.stream().filter(n -> n.startsWith(prefix)).toList();
                    if (!matches.isEmpty()) result.addAll(matches);
                    else if (unresolved != null) unresolved.add(token);
                }
                continue;
            }
            Pattern pattern = globToPattern(token);
            boolean matched = false;
            for (String name : all) {
                if (pattern.matcher(name).matches()) {
                    result.add(name);
                    matched = true;
                }
            }
            if (!matched && unresolved != null) {
                unresolved.add(token);
            }
        }
        return new ArrayList<>(result);
    }

    private static Pattern globToPattern(String glob) {
        StringBuilder sb = new StringBuilder();
        for (char c : glob.toCharArray()) {
            switch (c) {
                case '*' -> sb.append(".*");
                case '?' -> sb.append('.');
                default -> sb.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return Pattern.compile(sb.toString(), Pattern.CASE_INSENSITIVE);
    }

    /** "a_1_2" &lt; "a_1_10", digits compared as numbers */
    public static final Comparator<String> NATURAL = (a, b) -> {
        int i = 0;
        int j = 0;
        while (i < a.length() && j < b.length()) {
            char ca = a.charAt(i);
            char cb = b.charAt(j);
            if (Character.isDigit(ca) && Character.isDigit(cb)) {
                int si = i;
                int sj = j;
                while (i < a.length() && Character.isDigit(a.charAt(i))) {
                    i++;
                }
                while (j < b.length() && Character.isDigit(b.charAt(j))) {
                    j++;
                }
                String na = a.substring(si, i).replaceFirst("^0+(?=.)", "");
                String nb = b.substring(sj, j).replaceFirst("^0+(?=.)", "");
                int cmp = Integer.compare(na.length(), nb.length());
                if (cmp != 0) {
                    return cmp;
                }
                cmp = na.compareTo(nb);
                if (cmp != 0) {
                    return cmp;
                }
            } else {
                if (ca != cb) {
                    return Character.compare(ca, cb);
                }
                i++;
                j++;
            }
        }
        return Integer.compare(a.length() - i, b.length() - j);
    };
}
