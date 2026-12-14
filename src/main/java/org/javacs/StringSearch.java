package org.javacs;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.charset.CharacterCodingException;
import java.nio.file.*;
import java.util.*;
import java.util.logging.Logger;
import java.util.regex.Pattern;

public class StringSearch {
    // TODO cache the progress made by searching shorter queries
    static boolean containsWordMatching(Path java, String query) {
        return matchesTitleCase(new String(readBytes(java), StandardCharsets.UTF_8), query);
    }

    static int indexOfWord(String text, String word) {
        for (var i = text.indexOf(word); i != -1; i = text.indexOf(word, i + 1)) {
            var end = i + word.length();
            if ((i == 0 || !isWordChar(text.charAt(i - 1))) && (end == text.length() || !isWordChar(text.charAt(end)))) return i;
            if (i == text.length()) break;
        }
        return -1;
    }

    static boolean containsWord(Path java, String query) {
        return indexOfWord(new String(readBytes(java), StandardCharsets.UTF_8), query) != -1;
    }

    private static byte[] readBytes(Path java) {
        if (FileStore.activeDocuments().contains(java)) {
            return FileStore.contents(java).getBytes(StandardCharsets.UTF_8);
        }
        try {
            return Files.readAllBytes(java);
        } catch (NoSuchFileException e) {
            LOG.warning(e.getMessage());
            return new byte[0];
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * Check if `candidate` contains all the characters of `find`, in-order, case-insensitive. Matches can be
     * discontinuous if the letters of `find` match the first letters of words in `candidate` For example, fb matches
     * FooBar, but it doesn't match Foobar (exposed for testing)
     */
    public static boolean matchesTitleCase(CharSequence candidate, String find) {
        Objects.requireNonNull(candidate, "candidate is null");
        int i = 0;

        tokenLoop:
        while (i < candidate.length()) {
            i = startOfToken(candidate, i);

            for (char f : find.toCharArray()) {
                // If we have reached the end of candidate without matching all of find, fail
                if (i >= candidate.length()) return false;
                // If the next character in candidate matches, advance i
                else if (Character.toLowerCase(f) == Character.toLowerCase(candidate.charAt(i))) i++;
                else {
                    // Find the start of the next word
                    while (i < candidate.length()) {
                        char c = candidate.charAt(i);
                        // If the next character is not a word, try again with the next token
                        if (!isWordChar(c)) continue tokenLoop;
                        // TODO match things like fb ~ foo_bar
                        boolean isStartOfWord = Character.isUpperCase(c);
                        boolean isMatch = Character.toLowerCase(f) == Character.toLowerCase(c);
                        if (isStartOfWord && isMatch) {
                            i++;
                            break;
                        } else i++;
                    }
                    if (i >= candidate.length()) return false;
                }
            }
            // All of find was matched!
            return true;
        }
        return false;
    }

    private static int startOfToken(CharSequence candidate, int offset) {
        while (offset < candidate.length()) {
            char c = candidate.charAt(offset);
            if (isWordChar(c)) break;
            offset++;
        }
        return offset;
    }

    private static boolean isWordChar(char c) {
        return Character.isAlphabetic(c) || Character.isDigit(c) || c == '_' || c == '$';
    }

    private static final Pattern PACKAGE_LINE = Pattern.compile("^package +(.*);");
    private static final Pattern CLASS_START = Pattern.compile("^[\\w ]*class +\\w+");

    static String packageName(Path file) throws CharacterCodingException {
        try (var lines = FileStore.lines(file)) {
            for (var line = lines.readLine(); line != null; line = lines.readLine()) {
                if (CLASS_START.matcher(line).find()) return "";
                var matchPackage = PACKAGE_LINE.matcher(line);
                if (matchPackage.matches()) {
                    var id = matchPackage.group(1);
                    return id;
                }
            }
        } catch (CharacterCodingException e) {
            throw e;
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        // TODO fall back on parsing file
        return "";
    }

    public static boolean matchesPartialName(CharSequence candidate, CharSequence partialName) {
        if (candidate.length() < partialName.length()) return false;
        for (int i = 0; i < partialName.length(); i++) {
            if (candidate.charAt(i) != partialName.charAt(i)) return false;
        }
        return true;
    }

    private static final Logger LOG = Logger.getLogger("main");
}
