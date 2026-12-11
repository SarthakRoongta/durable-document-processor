package com.sarthakroongta.documents;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;

class DocumentProcessorTest {
    private final DocumentProcessor processor = new DocumentProcessor();

    @Test
    void decodesUtf8AndNormalizesNewlines() {
        var output = processor.process("text/plain", "Café tools\r\nDon't repeat.".getBytes(StandardCharsets.UTF_8));
        assertThat(output.text()).isEqualTo("Café tools\nDon't repeat.");
        assertThat(output.wordCount()).isEqualTo(4);
        assertThat(output.characterCount()).isEqualTo(output.text().length());
        assertThat(output.pageCount()).isNull();
    }

    @Test
    void extractsTextFromAnActualPdf() throws Exception {
        byte[] bytes;
        try (var pdf = new PDDocument(); var buffer = new ByteArrayOutputStream()) {
            var page = new PDPage();
            pdf.addPage(page);
            try (var stream = new PDPageContentStream(pdf, page)) {
                stream.beginText();
                stream.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                stream.newLineAtOffset(48, 720);
                stream.showText("One durable result");
                stream.endText();
            }
            pdf.save(buffer);
            bytes = buffer.toByteArray();
        }

        var output = processor.process("application/pdf", bytes);
        assertThat(output.text().strip()).isEqualTo("One durable result");
        assertThat(output.wordCount()).isEqualTo(3);
        assertThat(output.pageCount()).isEqualTo(1);
    }

    @Test
    void rejectsMalformedUtf8AndPdfWithStableErrorCodes() {
        assertThatThrownBy(() -> processor.process("text/plain", new byte[]{(byte) 0xc3, 0x28}))
                .isInstanceOf(DocumentProcessor.RejectedDocument.class).hasMessage("INVALID_UTF8");
        assertThatThrownBy(() -> processor.process("application/pdf", "not a PDF".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(DocumentProcessor.RejectedDocument.class).hasMessage("INVALID_PDF");
    }
}
