package com.termux.app.terminal.io;

import java.util.ArrayList;
import java.util.List;

public class FullTranscriptCopyQueue {

    public static final int MAX_PART_LENGTH = 200000;

    private final String sourceTranscript;
    private final List<String> parts;
    private int currentIndex = 0;

    public FullTranscriptCopyQueue(String transcript) {
        this.sourceTranscript = transcript != null ? transcript : "";
        this.parts = splitIntoParts(this.sourceTranscript, MAX_PART_LENGTH);
    }

    public boolean matchesTranscript(String transcript) {
        return sourceTranscript.equals(transcript != null ? transcript : "");
    }

    public int getPartCount() {
        return parts.size();
    }

    public int getCurrentPartNumber() {
        return currentIndex + 1;
    }

    public boolean isLastPart() {
        return currentIndex >= parts.size() - 1;
    }

    public String nextPart() {
        if (parts.isEmpty()) return "";
        String part = parts.get(currentIndex);
        currentIndex = (currentIndex + 1) % parts.size();
        return part;
    }

    private static List<String> splitIntoParts(String text, int maxLen) {
        List<String> result = new ArrayList<>();
        if (text.isEmpty()) {
            return result;
        }
        int len = text.length();
        int offset = 0;
        while (offset < len) {
            int end = Math.min(len, offset + maxLen);
            if (end < len) {
                int nl = text.lastIndexOf('\n', end);
                if (nl > offset + (maxLen / 2)) {
                    end = nl + 1;
                }
            }
            result.add(text.substring(offset, end));
            offset = end;
        }
        return result;
    }
}
