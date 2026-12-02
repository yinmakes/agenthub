package io.agenthub.server.config;

import io.agenthub.server.storage.Catalog;
import java.util.Map;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.server.ResponseStatusException;

@RestControllerAdvice
class ApiErrors {
    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    Map<String, String> invalid(IllegalArgumentException e) { return Map.of("message", e.getMessage()); }

    @ExceptionHandler(Catalog.MissingRecord.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    Map<String, String> missing(Catalog.MissingRecord e) { return Map.of("message", e.getMessage()); }

    @ExceptionHandler(DuplicateKeyException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    Map<String, String> conflict() { return Map.of("message", "该名称或标识已存在"); }

    @ExceptionHandler(ResponseStatusException.class)
    org.springframework.http.ResponseEntity<Map<String, String>> status(ResponseStatusException error) {
        return org.springframework.http.ResponseEntity.status(error.getStatusCode())
                .body(Map.of("message", error.getReason()));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    @ResponseStatus(HttpStatus.PAYLOAD_TOO_LARGE)
    Map<String, String> uploadLimit() { return Map.of("message", "ZIP 文件超过 2 MB"); }
}
