package com.veteransconnect.security;

import com.veteransconnect.exception.RateLimitExceededException;
import com.veteransconnect.repository.SavedResourceRepository;
import com.veteransconnect.repository.UserRepository;
import com.veteransconnect.service.ResourceSearchService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import static com.veteransconnect.support.SavedResourceFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Real security chain, authentication manager and users. Stub only the external search boundary. */
@SpringBootTest(properties = {
        "security.admission.api.client=5", "security.admission.auth.client=2",
        "security.admission.search.account=1", "security.admission.read.account=1",
        "security.admission.write.account=1", "security.auth-rate-limit.max-attempts=1",
        "security.auth-rate-limit.window-ms=60500"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class AdmissionSecurityTest {
    @Autowired MockMvc mvc;
    @Autowired UserRepository users;
    @Autowired SavedResourceRepository saved;
    @Autowired JwtService jwt;
    @Autowired CustomUserDetailsService identities;
    @Autowired PasswordEncoder encoder;
    @MockitoBean ResourceSearchService search;

    @Test
    void publicResponsesDoNotDiscloseEligibilityAndDeliveryIsBoundedAcrossPeers() throws Exception {
        var account = user("delivery@example.test");
        account.setEmailVerified(true);
        users.saveAndFlush(account);
        int peer = 110;
        for (String address : new String[]{account.getEmail(), "absent@example.test"}) {
            String body = "{\"email\":\"" + address + "\"}";
            for (String path : new String[]{"registration-email", "forgot-password", "registration-email"}) {
                mvc.perform(mutation(post("/api/v1/auth/" + path), peer++).content(body))
                        .andExpect(status().isAccepted()).andExpect(content().string(""))
                        .andExpect(cookie().doesNotExist("vc_session"));
            }
            limited(mvc.perform(mutation(post("/api/v1/auth/forgot-password"), peer++)
                    .content(body.replace(address, address.toUpperCase(java.util.Locale.ROOT)))), "900");
        }
    }

    @Test
    void disablementBlocksIssuedTokensAndPasswordAuthentication() throws Exception {
        String email = "disabled@example.test";
        String issued = token(email);
        var account = users.findByEmail(email).orElseThrow();
        account.setDisabled(true);
        account.setPasswordHash(encoder.encode("synthetic password"));
        users.saveAndFlush(account);
        mvc.perform(from(get("/api/v1/auth/me"), 125).header(HttpHeaders.AUTHORIZATION, "Bearer " + issued))
                .andExpect(status().isUnauthorized());
        mvc.perform(mutation(post("/api/v1/auth/login"), 126)
                .content("{\"email\":\"disabled@example.test\",\"password\":\"synthetic password\"}"))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.message").value("Invalid email or password"));
    }

    private String token(String email) {
        users.saveAndFlush(user(email));
        return jwt.generateToken(identities.loadUserByUsername(email));
    }

    private MockHttpServletRequestBuilder from(MockHttpServletRequestBuilder request, int peer) {
        return request.with(r -> {
            r.setRemoteAddr("192.0.2." + peer);
            return r;
        });
    }

    private MockHttpServletRequestBuilder mutation(MockHttpServletRequestBuilder request, int peer) throws Exception {
        Cookie cookie = mvc.perform(from(get("/api/v1/auth/csrf"), peer))
                .andExpect(status().isNoContent()).andReturn().getResponse().getCookie("XSRF-TOKEN");
        assertThat(cookie).isNotNull();
        return from(request, peer).cookie(cookie).header("X-XSRF-TOKEN", cookie.getValue())
                .contentType("application/json");
    }

    private void limited(ResultActions result, String delay) throws Exception {
        result.andExpect(status().isTooManyRequests())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, delay))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(content().contentTypeCompatibleWith("application/json"))
                .andExpect(content().string(RateLimitExceededException.BODY))
                .andExpect(jsonPath("$.status").value(429))
                .andExpect(cookie().doesNotExist("vc_session"));
    }

    @Test
    void rejectsMalformedOversizedAndAmbiguousRequestsBeforeServiceWork() throws Exception {
        String path = "/api/v1/auth/login";
        int peer = 70;
        for (String body : new String[]{"{", "[]", "{\"email\":\"private-marker\",\"email\":null}",
                "{\"email\":true}", "{\"password\":123}", "{} {}"}) {
            mvc.perform(mutation(post(path), peer++).content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("private-marker"))));
        }
        mvc.perform(mutation(post(path), peer++).content(" ".repeat(65534) + "{}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errors.email").exists());
        mvc.perform(mutation(post(path), peer++).content(" ".repeat(65535) + "{}"))
                .andExpect(status().isPayloadTooLarge());
        mvc.perform(mutation(post("/api/v1/auth/register"), peer++).content("{\"branchOfService\":\"secret-marker\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errors.branchOfService").exists())
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("secret-marker"))));
        mvc.perform(from(get("/api/v1/resources/search?keyword=" + "a".repeat(2041)), peer))
                .andExpect(status().isUriTooLong());
        verifyNoInteractions(search);
    }

    @Test
    void badSearchInputsCannotReachProviders() throws Exception {
        int peer = 90;
        for (String field : new String[]{"radius", "radius", "category", "zipCode", "keyword"}) {
            String value = switch (field) {
                case "radius" -> peer == 90 ? "1.5" : "101";
                case "keyword" -> "x".repeat(101);
                default -> "private-marker";
            };
            var request = get("/api/v1/resources/search").param(field, value);
            if (!field.equals("zipCode")) request.param("zipCode", "12345");
            mvc.perform(from(request, peer).header(HttpHeaders.AUTHORIZATION, "Bearer " + token("query" + peer++ + "@example.test")))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errors." + field).exists())
                    .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("private-marker"))));
        }
        verifyNoInteractions(search);
    }

    @Test
    void unexpectedErrorsNeverEchoPrivateValues() throws Exception {
        String email = "unexpected@example.test";
        when(search.search("12345", null, null, null, email)).thenThrow(new RuntimeException("secret-marker"));
        mvc.perform(from(get("/api/v1/resources/search"), 101).param("zipCode", "12345")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(email)))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.message").value("Unable to complete request"))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("secret-marker"))));
    }

    @Test
    void knownAndUnknownLoginsReceiveTheSameFailureAndThrottleAcrossPeers() throws Exception {
        var known = user("known@example.test");
        known.setPasswordHash(encoder.encode("synthetic-correct-password"));
        users.saveAndFlush(known);
        int peer = 10;
        for (String email : new String[]{known.getEmail(), "unknown@example.test"}) {
            String body = """
                    {"email":"%s","password":"incorrect-marker"}
                    """.formatted(email);
            mvc.perform(mutation(post("/api/v1/auth/login"), peer++).content(body))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.message").value("Invalid email or password"))
                    .andExpect(cookie().doesNotExist("vc_session"));
            limited(mvc.perform(mutation(post("/api/v1/auth/login"), peer++).content(body.replace(email, " " + email.toUpperCase(java.util.Locale.ROOT) + " "))), "61");
        }
    }

    @Test
    void unverifiedRegistrationIsGenericAndRejectionsNeverIssueSessions() throws Exception {
        users.saveAndFlush(user("existing@example.test"));
        String body = """
                {"email":"existing@example.test","password":"password-marker","firstName":"Test",
                 "lastName":"Synthetic","branchOfService":"ARMY","zipCode":"12345"}
                """;
        mvc.perform(mutation(post("/api/v1/auth/register"), 20).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Invalid or expired link"))
                .andExpect(cookie().doesNotExist("vc_session"));
        limited(mvc.perform(mutation(post("/api/v1/auth/register"), 21).content(body)), "61");
    }

    @Test
    void invalidBodiesSpendClientBudgetBeforeValidationAndCannotRotateForwardingHeaders() throws Exception {
        for (String path : new String[]{"login", "register"}) {
            mvc.perform(mutation(post("/api/v1/auth/" + path), 30)
                    .header("X-Forwarded-For", "203.0.113.1").content("{}")).andExpect(status().isBadRequest());
        }
        limited(mvc.perform(mutation(post("/api/v1/auth/login"), 30)
                .header("X-Forwarded-For", "203.0.113.2").header("CF-Connecting-IP", "203.0.113.3")
                .header("Forwarded", "for=203.0.113.4").content("{")), "60");
        mvc.perform(mutation(post("/api/v1/auth/login"), 31).content("{}")).andExpect(status().isBadRequest());
        mvc.perform(mutation(post("/api/v1/auth/logout"), 30)).andExpect(status().isNoContent());
    }

    @Test
    void earlyClientLimitProtectsJwtAndCsrfFailuresButLeavesSessionCleanupAvailable() throws Exception {
        for (int i = 0; i < 5; i++) {
            mvc.perform(from(post("/api/v1/auth/login"), 40)).andExpect(status().isForbidden());
        }
        limited(mvc.perform(from(get("/api/v1/auth/me"), 40)
                .header(HttpHeaders.AUTHORIZATION, "Bearer invalid-marker")), "60");
        mvc.perform(mutation(post("/api/v1/auth/logout"), 40)).andExpect(status().isNoContent());
        mvc.perform(from(get("/actuator/health"), 40)).andExpect(status().isOk());
    }

    @Test
    void authenticatedSearchUsesStoredPrincipalAcrossPeersAndIgnoresSubmittedIdentity() throws Exception {
        String alice = token("search-a@example.test");
        String bob = token("search-b@example.test");
        String path = "/api/v1/resources/search";
        mvc.perform(from(get(path), 50).param("zipCode", "12345")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + alice)).andExpect(status().isOk());
        limited(mvc.perform(from(get(path), 51).param("zipCode", "54321").param("keyword", "query-marker")
                .param("email", "search-b@example.test").header(HttpHeaders.AUTHORIZATION, "Bearer " + alice)), "60");
        mvc.perform(from(get(path), 50).param("zipCode", "12345")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + bob)).andExpect(status().isOk());
        verify(search).search("12345", null, null, null, "search-a@example.test");
        verify(search).search("12345", null, null, null, "search-b@example.test");
        verifyNoMoreInteractions(search);
    }

    @Test
    void providerAdmissionUsesTheSameSanitizedResponse() throws Exception {
        String email = "provider@example.test";
        when(search.search("12345", null, null, null, email))
                .thenThrow(new RateLimitExceededException("internal-provider-marker"));
        limited(mvc.perform(from(get("/api/v1/resources/search"), 55).param("zipCode", "12345")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(email))), "60");
    }

    @Test
    void readsAndWritesAreIndependentButNotesAndDeleteShareTheWriteCap() throws Exception {
        String email = "owner@example.test";
        String auth = "Bearer " + token(email);
        var row = saved.saveAndFlush(resource(users.findByEmail(email).orElseThrow(), "fixture", "VA"));
        String path = "/api/v1/resources/saved/" + row.getId();
        mvc.perform(from(get("/api/v1/resources/saved"), 60).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk());
        limited(mvc.perform(from(get("/api/v1/auth/me"), 61).header(HttpHeaders.AUTHORIZATION, auth)), "60");
        mvc.perform(mutation(patch(path + "/notes"), 60).header(HttpHeaders.AUTHORIZATION, auth)
                .content("{\"notes\":\"updated\"}")).andExpect(status().isOk());
        limited(mvc.perform(mutation(delete(path), 61).header(HttpHeaders.AUTHORIZATION, auth)), "60");
        limited(mvc.perform(mutation(post("/api/v1/resources/saved"), 62)
                .header(HttpHeaders.AUTHORIZATION, auth).content("{}")), "60");
        assertThat(saved.findById(row.getId()).orElseThrow().getNotes()).isEqualTo("updated");
    }
}
