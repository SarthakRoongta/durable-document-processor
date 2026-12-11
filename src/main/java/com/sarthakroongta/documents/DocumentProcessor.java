package com.sarthakroongta.documents;

import java.io.IOException;
import java.io.Writer;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.stereotype.Component;

@Component
class DocumentProcessor {
    static final int MAX_INPUT_BYTES = 1024 * 1024;
    private static final int MAX_OUTPUT_CHARACTERS = 512 * 1024;
    private static final int MAX_PDF_PAGES = 100;
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]+(?:['’][\\p{L}\\p{N}]+)*");

    Output process(String contentType, byte[] input) {
        return switch (contentType) {
            case "text/plain" -> processText(input);
            case "application/pdf" -> processPdf(input);
            default -> throw new RejectedDocument("UNSUPPORTED_CONTENT_TYPE");
        };
    }

    private Output processText(byte[] input) {
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(input)).toString();
            return summarize(text, null);
        } catch (CharacterCodingException invalidUtf8) {
            throw new RejectedDocument("INVALID_UTF8");
        }
    }

    private Output processPdf(byte[] input) {
        try (var pdf = Loader.loadPDF(input)) {
            int pages = pdf.getNumberOfPages();
            if (pages < 1 || pages > MAX_PDF_PAGES) {
                throw new RejectedDocument("PDF_PAGE_LIMIT");
            }
            if (pdf.isEncrypted()) {
                throw new RejectedDocument("ENCRYPTED_PDF");
            }
            var text = new BoundedText();
            new PDFTextStripper().writeText(pdf, text);
            return summarize(text.toString(), pages);
        } catch (InvalidPasswordException encrypted) {
            throw new RejectedDocument("ENCRYPTED_PDF");
        } catch (IOException invalidPdf) {
            throw new RejectedDocument("INVALID_PDF");
        }
    }

    private Output summarize(String raw, Integer pages) {
        if (raw.length() > MAX_OUTPUT_CHARACTERS) {
            throw new RejectedDocument("OUTPUT_LIMIT");
        }
        String text = raw.replace("\r\n", "\n").replace('\r', '\n').replace("\u0000", "");
        int wordCount = Math.toIntExact(WORD.matcher(text).results().count());
        return new Output(text, wordCount, text.codePointCount(0, text.length()), pages);
    }

    record Output(String text, int wordCount, int characterCount, Integer pageCount) {}

    static final class RejectedDocument extends RuntimeException {
        RejectedDocument(String code) {
            super(code);
        }
    }

    private static final class BoundedText extends Writer {
        private final StringBuilder text = new StringBuilder();

        @Override
        public void write(char[] chars, int offset, int length) {
            if (length > MAX_OUTPUT_CHARACTERS - text.length()) {
                throw new RejectedDocument("OUTPUT_LIMIT");
            }
            text.append(chars, offset, length);
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}

        @Override
        public String toString() {
            return text.toString();
        }
    }
}
