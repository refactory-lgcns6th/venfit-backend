package com.venfit.crawler;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;

/** 받은 바이트에서 글만 뽑는다. */
class PageText {

    /** 웹에서 EUC-KR은 윈도의 확장 완성형(CP949)을 뜻한다. JDK의 EUC-KR은 '똠' 같은 글자를 읽지 못한다. */
    private static final Charset KOREAN = Charset.forName("x-windows-949");

    private PageText() {}

    /** charset은 응답 헤더에 적힌 문자 집합. 없으면 null. */
    static String of(byte[] content, boolean html, Charset charset) {
        if (!html) {
            return new String(content, korean(content, charset));
        }
        Document page = parse(content, charset);
        Charset actual = korean(content, page.charset());
        return (actual.equals(page.charset()) ? page : parse(content, actual)).text();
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

    private static Document parse(byte[] content, Charset charset) {
        try {
            return Jsoup.parse(
                    new ByteArrayInputStream(content), charset == null ? null : charset.name(), "");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
