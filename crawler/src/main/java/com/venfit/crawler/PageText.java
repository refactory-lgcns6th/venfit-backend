package com.venfit.crawler;

import com.venfit.crawler.ReadFailure.Reason;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import org.jsoup.Jsoup;
import org.jsoup.internal.StringUtil;
import org.jsoup.nodes.CDataNode;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.jsoup.parser.Parser;
import org.jsoup.parser.StreamParser;
import org.jsoup.parser.Tag;
import org.jsoup.select.NodeVisitor;

/** 받은 바이트에서 글만 뽑는다. */
class PageText {

    /** 웹에서 EUC-KR은 윈도의 확장 완성형(CP949)을 뜻한다. JDK의 EUC-KR은 '똠' 같은 글자를 읽지 못한다. */
    private static final Charset KOREAN = Charset.forName("x-windows-949");

    /** 요소와 속성을 더한 수. 5MB보다 작아도 태그를 되풀이하면 문서가 수 GB로 불어난다. */
    static final int MAX_PARTS = 500_000;

    private PageText() {}

    /** charset은 응답 헤더에 적힌 문자 집합. 없으면 null. */
    static String of(byte[] content, boolean html, Charset charset) {
        if (!html) {
            return new String(content, korean(content, charset));
        }
        return text(new String(content, korean(content, declared(content, charset))));
    }

    /** 문서를 다 만들기 전에 센다. 힙이 거의 차면 요청 하나의 실패로 끝나지 않고 서비스 전체가 멈춘다. */
    private static String text(String html) {
        try (var parser = new StreamParser(Parser.htmlParser())) {
            parser.parse(html.startsWith("\uFEFF") ? html.substring(1) : html, "");
            int parts = 0;
            for (var elements = parser.iterator(); elements.hasNext(); ) {
                parts += 1 + elements.next().attributesSize();
                if (parts > MAX_PARTS) {
                    throw new ReadFailure(Reason.TOO_LARGE);
                }
                if (Thread.currentThread().isInterrupted()) {
                    throw new ReadFailure(Reason.TIMEOUT);
                }
            }
            var lines = new Lines();
            lines.traverse(parser.document());
            return lines.text();
        }
    }

    private static final class Lines implements NodeVisitor {
        private final StringBuilder text = new StringBuilder();
        private int cellDepth = -1;
        private int inlineBoundary = -1;
        private boolean nextCell;

        @Override
        public void head(Node node, int depth) {
            if (Thread.currentThread().isInterrupted()) {
                throw new ReadFailure(Reason.TIMEOUT);
            }
            if (node instanceof TextNode content) {
                if (inlineBoundary >= 0 && !content.isBlank()) {
                    space();
                    inlineBoundary = -1;
                }
                if (cellDepth < 0 && preservesWhitespace(content)) {
                    String raw = content.getWholeText();
                    int start = 0;
                    if (text.isEmpty()) {
                        while (start < raw.length() && raw.charAt(start) <= ' ') {
                            start++;
                        }
                    }
                    text.append(raw, start, raw.length());
                } else {
                    StringUtil.appendNormalisedWhitespace(
                            text, content.getWholeText(), atBoundary());
                }
            } else if (node instanceof Element element) {
                if (cellDepth < 0 && (element.nameIs("td") || element.nameIs("th"))) {
                    if (nextCell) {
                        trimSpaces();
                        text.append('\t');
                    }
                    nextCell = true;
                    cellDepth = depth;
                } else if (element.nameIs("script") || element.nameIs("style")) {
                    space();
                } else if (element.isBlock() || element.nameIs("br")) {
                    separate();
                    if (cellDepth < 0 && element.nameIs("tr")) {
                        nextCell = false;
                    }
                } else if (inlineBoundary < 0 && element.tag().is(Tag.TextBoundary)) {
                    inlineBoundary = depth;
                }
            }
        }

        @Override
        public void tail(Node node, int depth) {
            if (node instanceof Element element) {
                if (inlineBoundary == depth) {
                    inlineBoundary = -1;
                }
                if (cellDepth == depth) {
                    trimSpaces();
                    cellDepth = -1;
                } else if (element.nameIs("script")
                        || element.nameIs("style")
                        || element.tag().is(Tag.TextBoundary)
                        || element.tag().isInline() && hasBlockChild(element)) {
                    Node next = element.nextSibling();
                    if (next instanceof TextNode
                            || next instanceof Element sibling && sibling.tag().isInline()) {
                        space();
                    }
                } else if (element.isBlock()) {
                    separate();
                }
            }
        }

        private static boolean hasBlockChild(Element element) {
            for (int i = 0; i < element.childNodeSize(); i++) {
                if (element.childNode(i) instanceof Element child && child.isBlock()) {
                    return true;
                }
            }
            return false;
        }

        private static boolean preservesWhitespace(TextNode node) {
            if (node instanceof CDataNode) {
                return true;
            }
            // jsoup의 text()와 같은 범위에서 공백 보존 태그를 찾는다.
            Node parent = node.parent();
            for (int i = 0; i < 6 && parent instanceof Element element; i++) {
                if (element.tag().preserveWhitespace()) {
                    return true;
                }
                parent = element.parent();
            }
            return false;
        }

        private boolean atBoundary() {
            return text.isEmpty() || StringUtil.isWhitespace(text.charAt(text.length() - 1));
        }

        private void space() {
            if (!atBoundary()) {
                text.append(' ');
            }
        }

        private void separate() {
            if (cellDepth >= 0) {
                space();
            } else {
                trimSpaces();
                if (!text.isEmpty() && text.charAt(text.length() - 1) != '\n') {
                    text.append('\n');
                }
            }
        }

        private void trimSpaces() {
            while (!text.isEmpty() && text.charAt(text.length() - 1) == ' ') {
                text.setLength(text.length() - 1);
            }
        }

        private String text() {
            int end = text.length();
            while (end > 0 && text.charAt(end - 1) == '\n') {
                end--;
            }
            return text.substring(0, end);
        }
    }

    /** 문자 집합을 적지 않았거나 UTF-8로 잘못 적은 한국어 페이지도 읽는다. */
    private static Charset korean(byte[] content, Charset declared) {
        if (declared != null && declared.name().equals("EUC-KR")) {
            return KOREAN;
        }
        if (declared != null && !declared.equals(StandardCharsets.UTF_8)) {
            return declared;
        }
        return !readable(content, StandardCharsets.UTF_8) && readable(content, KOREAN)
                ? KOREAN
                : StandardCharsets.UTF_8;
    }

    private static boolean readable(byte[] content, Charset charset) {
        try {
            charset.newDecoder().decode(ByteBuffer.wrap(content));
            return true;
        } catch (CharacterCodingException e) {
            return false;
        }
    }

    /** BOM, 응답 헤더, meta 순서로 찾은 문자 집합. jsoup이 meta를 찾는 범위인 앞 5KB만 읽는다. */
    private static Charset declared(byte[] content, Charset charset) {
        try {
            return Jsoup.parse(
                            new ByteArrayInputStream(
                                    content, 0, Math.min(content.length, 5 * 1024)),
                            charset == null ? null : charset.name(),
                            "")
                    .charset();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
