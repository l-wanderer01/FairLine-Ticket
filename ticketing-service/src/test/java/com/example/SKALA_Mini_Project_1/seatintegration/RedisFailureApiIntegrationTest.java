package com.example.SKALA_Mini_Project_1.seatintegration;

import com.example.SKALA_Mini_Project_1.global.jwt.JwtUtil;
import com.example.SKALA_Mini_Project_1.global.redis.RedisTokenBlacklistService;
import com.example.SKALA_Mini_Project_1.seatintegration.RedisFaultProxy.Mode;
import java.time.Duration;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.redisson.spring.data.connection.RedissonConnectionFactory;
import org.redisson.spring.starter.RedissonAutoConfigurationCustomizer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.reset;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Issue #29: what the API answers, through the real security filters, while the connection to Redis is broken. */
@AutoConfigureMockMvc
@Import(RedisFailureApiIntegrationTest.RedisThroughProxy.class)
@TestPropertySource(properties = {
        "spring.data.redis.timeout=300ms",
        "spring.data.redis.connect-timeout=300ms"
})
class RedisFailureApiIntegrationTest extends SeatIntegrationSupport {
    private static final String SEAT_401 =
            "{\"scheduleId\":301,\"section\":\"%s\",\"rowNumber\":%d,\"seatNumber\":%d}";
    private static final String BATCH = "{\"concertId\":201,\"seatIds\":[401,402]}";

    private static RedisFaultProxy proxy;

    @Autowired MockMvc mvc;
    @Autowired JwtUtil jwt;
    @MockitoSpyBean RedisTokenBlacklistService blacklist;

    /** The base class registers the address of the container. This runs later and replaces it with the proxy. */
    @TestConfiguration
    static class RedisThroughProxy {
        @Bean
        RedissonAutoConfigurationCustomizer redisThroughProxy() {
            proxy = new RedisFaultProxy(REDIS.getHost(), REDIS.getMappedPort(6379));
            // The three retries of Redisson are kept. Only the pause between them is shortened (default 1.5 seconds).
            return config -> config.useSingleServer()
                    .setAddress("redis://127.0.0.1:" + proxy.port())
                    .setRetryInterval(50);
        }
    }

    @AfterAll
    static void closeProxy() throws Exception {
        proxy.close();
    }

    private String seat401;

    @BeforeEach
    void seat401Request() {
        seat401 = jdbc.queryForObject("select section, row_number, seat_number from concert.seats where id=401",
                (row, i) -> SEAT_401.formatted(row.getString(1), row.getInt(2), row.getInt(3)));
    }

    @AfterEach
    void recover() {
        reset(blacklist);
        proxy.set(Mode.FORWARD);
        await().atMost(Duration.ofSeconds(20)).ignoreExceptions()
                .until(() -> redis.hasKey("any") != null);
    }

    static Stream<Arguments> outages() {
        return Stream.of(Mode.DISCONNECT, Mode.HANG).flatMap(mode -> Stream.of(
                Arguments.of(mode, "POST", "/api/seats/hold"),
                Arguments.of(mode, "POST", "/api/seats/holds"),
                Arguments.of(mode, "DELETE", "/api/seats/hold"),
                Arguments.of(mode, "POST", "/api/seats/leave?concertId=201&scheduleId=301"),
                Arguments.of(mode, "POST", "/api/bookings")));
    }

    @ParameterizedTest(name = "{0}: {1} {2}")
    @MethodSource("outages")
    void loggedInUserGets503WhenTheLogoutListCannotBeRead(Mode mode, String method, String path) throws Exception {
        proxy.set(mode);
        expectUnavailable(call(method, path));
    }

    /** Redis fails after the request has been authenticated. */
    @ParameterizedTest(name = "{0}: {1} {2}")
    @MethodSource("outages")
    void loggedInUserGets503WhenTheSeatOperationFails(Mode mode, String method, String path) throws Exception {
        doReturn(false).when(blacklist).isBlacklisted(anyString());
        proxy.set(mode);
        expectUnavailable(call(method, path));
    }

    @ParameterizedTest
    @EnumSource(value = Mode.class, names = {"DISCONNECT", "HANG"})
    void requestsWithoutAValidTokenStillGet401(Mode mode) throws Exception {
        proxy.set(mode);
        mvc.perform(post401()).andExpect(status().isUnauthorized());
        mvc.perform(post401().header(HttpHeaders.AUTHORIZATION, "Bearer not-a-token"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void loggedOutTokenGets401() throws Exception {
        String token = jwt.generateToken(101L, "a@example.test");
        blacklist.addToBlacklist(token, 60_000);
        mvc.perform(post401().header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isUnauthorized());
        assertThat(owner(401)).isNull();
    }

    /** A public path never needed the token, so it must not start to depend on Redis. */
    @ParameterizedTest
    @EnumSource(value = Mode.class, names = {"DISCONNECT", "HANG"})
    void publicPathStaysAvailable(Mode mode) throws Exception {
        proxy.set(mode);
        mvc.perform(get("/v3/api-docs").header(HttpHeaders.AUTHORIZATION, bearer())).andExpect(status().isOk());
    }

    /** The error does not tell whether the seat is held. Sending the same request again must be safe. */
    @ParameterizedTest
    @EnumSource(value = Mode.class, names = {"DISCONNECT", "HANG", "DROP_REPLIES"})
    void holdCanBeRepeatedAfter503(Mode mode) throws Exception {
        doReturn(false).when(blacklist).isBlacklisted(anyString());
        proxy.set(mode);
        expectUnavailable(call("POST", "/api/seats/holds"));
        recover();

        boolean heldByFailedRequest = owner(401) != null;
        assertThat(heldByFailedRequest).isEqualTo(owner(402) != null);
        if (mode == Mode.DROP_REPLIES) assertThat(heldByFailedRequest).as("Redis ran the script").isTrue();

        call("POST", "/api/seats/holds").andExpect(status().isOk());
        assertThat(owner(401)).isEqualTo("101");
        assertThat(owner(402)).isEqualTo("101");
        assertThat(redis.opsForSet().members(holds(101))).containsExactlyInAnyOrder("401", "402");
    }

    @Test
    void theApplicationReachesRedisThroughTheProxy() {
        assertThat(redis.hasKey("any")).isFalse();
        assertThat(redis.getConnectionFactory()).isInstanceOf(RedissonConnectionFactory.class);
        proxy.set(Mode.DISCONNECT);
        assertThatThrownBy(() -> redis.hasKey("any")).isInstanceOf(DataAccessException.class);
    }

    private void expectUnavailable(ResultActions result) throws Exception {
        result.andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value(503))
                .andExpect(jsonPath("$.message").isNotEmpty());
    }

    private ResultActions call(String method, String path) throws Exception {
        String body = path.endsWith("/hold") ? seat401 : BATCH;
        return mvc.perform(request(HttpMethod.valueOf(method), path)
                .contentType(MediaType.APPLICATION_JSON).content(body)
                .header(HttpHeaders.AUTHORIZATION, bearer()));
    }

    private MockHttpServletRequestBuilder post401() {
        return request(HttpMethod.POST, "/api/seats/hold").contentType(MediaType.APPLICATION_JSON).content(seat401);
    }

    private String bearer() {
        return "Bearer " + jwt.generateToken(101L, "a@example.test");
    }
}
