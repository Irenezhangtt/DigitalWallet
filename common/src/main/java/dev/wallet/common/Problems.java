package dev.wallet.common;

import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.http.*;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.http.converter.HttpMessageNotReadableException;
import java.io.IOException;
import java.util.*;

@RestControllerAdvice
public class Problems {
    public static Map<String,Object> body(int status, String code, String detail) {
        Map<String,Object> b = new LinkedHashMap<>();
        b.put("type", "https://wallet.local/problems/" + code.toLowerCase(Locale.ROOT).replace('_','-'));
        b.put("title", code); b.put("status",status); b.put("detail",detail); b.put("code",code);
        b.put("traceId", Optional.ofNullable(MDC.get("traceId")).orElse("unavailable"));
        return b;
    }
    @ExceptionHandler(ApiException.class)
    ResponseEntity<?> api(ApiException ex) {
        var builder=ResponseEntity.status(ex.status).contentType(MediaType.APPLICATION_PROBLEM_JSON);
        if(ex.status==409 && ex.code.equals("REQUEST_IN_PROGRESS")) builder.header("Retry-After","1");
        if(ex.status==429) builder.header("Retry-After","60");
        var result=body(ex.status,ex.code,ex.getMessage());
        if(ex.code.equals("VALIDATION_FAILED")) result.put("errors",List.of(Map.of("field","request","message",ex.getMessage())));
        return builder.body(result);
    }
    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<?> validation(MethodArgumentNotValidException ex) {
        var b=body(400,"VALIDATION_FAILED","Invalid input");
        b.put("errors",ex.getBindingResult().getFieldErrors().stream()
            .map(e->Map.of("field",e.getField(),"message",Objects.toString(e.getDefaultMessage(),"Invalid"))).toList());
        return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_PROBLEM_JSON).body(b);
    }
    @ExceptionHandler({IllegalArgumentException.class,HttpMessageNotReadableException.class,
        org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class,
        org.springframework.web.bind.MissingRequestHeaderException.class,HandlerMethodValidationException.class})
    ResponseEntity<?> bad(Exception ex) {
        var b=body(400,"VALIDATION_FAILED","Malformed request");
        b.put("errors",List.of(Map.of("field","request","message","Check field values and formats")));
        return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_PROBLEM_JSON).body(b);
    }
    @ExceptionHandler(Exception.class)
    ResponseEntity<?> unexpected(Exception ex) {
        org.slf4j.LoggerFactory.getLogger(Problems.class).error("Unhandled request failure: {}",ex.getClass().getSimpleName());
        return ResponseEntity.internalServerError().contentType(MediaType.APPLICATION_PROBLEM_JSON)
            .body(body(500,"INTERNAL_ERROR","An unexpected error occurred"));
    }
    public static void security(HttpServletResponse r,int status,String code) throws IOException {
        r.setStatus(status); r.setContentType("application/problem+json");
        new com.fasterxml.jackson.databind.ObjectMapper().writeValue(r.getOutputStream(),body(status,code,code));
    }
}
