package dev.kkrausse.kindlecontext;

import com.google.mlkit.vision.text.Text;

import java.util.List;
import java.util.regex.Pattern;

/** Turns recognized screenshot text into page prose: paragraphs kept, line-end hyphens joined. */
final class PageText {
    // Kindle's footer, the floating K button and the selection toolbar, which are on screen but not part of the book.
    private static final Pattern NOT_PROSE = Pattern.compile(
            "(?i)^(location \\d+ of \\d+.*|page \\d+ of \\d+.*|\\d+%|\\d+ min(s)? left in (chapter|book).*"
                    + "|k|copy|copied|copied to clipboard|highlight|note|share|search|translate|more|delete highlight)$");

    private PageText() {
    }

    static String fromBlocks(List<Text.TextBlock> blocks) {
        StringBuilder page = new StringBuilder();
        for (Text.TextBlock block : blocks) {
            StringBuilder paragraph = new StringBuilder();
            for (Text.Line line : block.getLines()) {
                String value = line.getText().trim();
                if (value.isEmpty() || NOT_PROSE.matcher(value).matches()) {
                    continue;
                }
                int end = paragraph.length();
                if (end > 1 && paragraph.charAt(end - 1) == '-'
                        && Character.isLetter(paragraph.charAt(end - 2))
                        && Character.isLowerCase(value.charAt(0))) {
                    paragraph.setLength(end - 1);
                } else if (end > 0) {
                    paragraph.append(' ');
                }
                paragraph.append(value);
            }
            if (paragraph.length() > 0) {
                if (page.length() > 0) {
                    page.append("\n\n");
                }
                page.append(paragraph);
            }
        }
        return page.toString();
    }
}
