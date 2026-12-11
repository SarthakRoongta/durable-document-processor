package com.sarthakroongta.documents;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/jobs")
@ConditionalOnProperty(name = "processor.role", havingValue = "api")
class DocumentApi {
    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");
    private final DocumentJobs jobs;

    DocumentApi(DocumentJobs jobs) {
        this.jobs = jobs;
    }

    @PostMapping
    ResponseEntity<DocumentJobs.JobView> submit(@RequestHeader("Idempotency-Key") String key,
                                                 HttpServletRequest request) throws IOException {
        if (!KEY.matcher(key).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid Idempotency-Key");
        }
        String contentType = contentType(request.getContentType());
        int limit = DocumentProcessor.MAX_INPUT_BYTES;
        if (request.getContentLengthLong() > limit) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "Maximum upload is 1 MiB");
        }
        byte[] content = request.getInputStream().readNBytes(limit + 1);
        if (content.length > limit) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "Maximum upload is 1 MiB");
        }
        if (content.length == 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Document is empty");
        }

        try {
            var submission = jobs.submit(key, contentType, content);
            var status = submission.created() ? HttpStatus.ACCEPTED : HttpStatus.OK;
            return ResponseEntity.status(status).location(URI.create("/jobs/" + submission.job().id()))
                    .body(submission.job());
        } catch (DocumentJobs.ConflictingSubmission conflict) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Idempotency-Key is already associated with a different document");
        }
    }

    @GetMapping("/{id}")
    DocumentJobs.JobView find(@PathVariable UUID id) {
        return jobs.find(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    private static String contentType(String header) {
        if (header != null) {
            try {
                MediaType type = MediaType.parseMediaType(header);
                String media = (type.getType() + "/" + type.getSubtype()).toLowerCase(Locale.ROOT);
                if ("application/pdf".equals(media)) {
                    return media;
                }
                if ("text/plain".equals(media)
                        && (type.getCharset() == null || StandardCharsets.UTF_8.equals(type.getCharset()))) {
                    return media;
                }
            } catch (InvalidMediaTypeException invalid) {
                throw new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Invalid Content-Type");
            }
        }
        throw new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Use application/pdf or UTF-8 text/plain");
    }
}
