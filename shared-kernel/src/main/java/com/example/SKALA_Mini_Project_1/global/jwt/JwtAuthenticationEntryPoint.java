package com.example.SKALA_Mini_Project_1.global.jwt;

import java.io.IOException;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.stereotype.Component;

import com.example.SKALA_Mini_Project_1.common.GlobalExceptionHandler;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;

/**
 * Answers requests that need a login but were not authenticated. 401 means that the user has to log in again, and the
 * web client then deletes its token. If the token could not be checked because Redis failed, the answer is 503.
 */
@Component
@RequiredArgsConstructor
public class JwtAuthenticationEntryPoint implements AuthenticationEntryPoint {

    private static final String TOKEN_CHECK_FAILED = JwtAuthenticationEntryPoint.class.getName() + ".TOKEN_CHECK_FAILED";

    private final ObjectMapper objectMapper;

    static void markTokenCheckFailed(HttpServletRequest request) {
        request.setAttribute(TOKEN_CHECK_FAILED, true);
    }

    @Override
    public void commence(HttpServletRequest request, HttpServletResponse response, AuthenticationException exception)
            throws IOException {
        if (request.getAttribute(TOKEN_CHECK_FAILED) != null) {
            write(response, HttpStatus.SERVICE_UNAVAILABLE, GlobalExceptionHandler.TEMPORARILY_UNAVAILABLE);
        } else {
            write(response, HttpStatus.UNAUTHORIZED, "로그인이 필요합니다. 다시 로그인 후 시도해주세요.");
        }
    }

    private void write(HttpServletResponse response, HttpStatus status, String message) throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write(objectMapper.writeValueAsString(Map.of(
                "status", status.value(),
                "message", message
        )));
    }
}
