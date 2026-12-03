package io.github.duduri97.spatial;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spatial.auth.demo-endpoints.enabled=true",
        "spatial.auth.mail.mock=true"
})
@AutoConfigureMockMvc
class UnifiedAuthIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void idPwLockoutShadowCounterUnlockAndAesGcmIvRotationWorkOnUnifiedTable() throws Exception {
        // 1. Unknown ID triggers identical shadow failure counter progression (anti-enumeration)
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginId\":\"ghost-user-99\",\"password\":\"Wrong#1234\"}"))
                .andExpect(status().isUnauthorized());

        // 2. 5 consecutive wrong passwords lock operator01
        for (int i = 0; i < 5; i++) {
            mockMvc.perform(post("/api/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"loginId\":\"operator01\",\"password\":\"Wrong#9999\"}"))
                    .andExpect(status().isUnauthorized());
        }

        // 3. Even correct password returns 423 LOCKED while locked
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginId\":\"operator01\",\"password\":\"Spatial#2026!\"}"))
                .andExpect(status().isLocked());

        // 4. Admin unlock restores login
        mockMvc.perform(post("/api/auth/admin/unlock/operator01")).andExpect(status().isOk());

        MvcResult okLogin = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginId\":\"operator01\",\"password\":\"Spatial#2026!\"}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode loginJson = mapper.readTree(okLogin.getResponse().getContentAsString());
        assertThat(loginJson.get("authenticated").asBoolean()).isTrue();
        assertThat(loginJson.get("authMethod").asString()).isEqualTo("IDPW");
        assertThat(loginJson.get("accessToken").asString()).contains(".");

        // 5. AES-256-GCM IV rotation produces brand-new ciphertext while keeping identical HMAC Blind Index
        MvcResult beforeRot = mockMvc.perform(get("/api/auth/crypto-inspector")).andExpect(status().isOk()).andReturn();
        JsonNode arr = mapper.readTree(beforeRot.getResponse().getContentAsString());
        String beforeCipher = null;
        String beforeBlind = null;
        for (JsonNode n : arr) {
            if ("operator01".equals(n.get("loginId").asString())) {
                beforeCipher = n.get("emailCiphertextEnvelope").asString();
                beforeBlind = n.get("emailBlindIndexPrefix").asString();
            }
        }
        assertThat(beforeCipher).startsWith("v1:k1:");

        MvcResult afterRot = mockMvc.perform(post("/api/auth/crypto-inspector/rotate-iv/operator01"))
                .andExpect(status().isOk()).andReturn();
        JsonNode rotJson = mapper.readTree(afterRot.getResponse().getContentAsString());
        assertThat(rotJson.get("emailCiphertextEnvelope").asString()).isNotEqualTo(beforeCipher);
        assertThat(rotJson.get("emailBlindIndexPrefix").asString()).isEqualTo(beforeBlind);
    }

    @Test
    void ssoSingleUseNonceBlocksReplayAndEmailOtpEnforcesOneTimeConsume() throws Exception {
        // 1. Issue & exchange SSO assertion
        MvcResult issued = mockMvc.perform(post("/api/auth/sso/issue-demo-assertion")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subject\":\"sso-sub-9001\",\"email\":\"sso-eng@example.invalid\"}"))
                .andExpect(status().isOk()).andReturn();
        String assertionToken = mapper.readTree(issued.getResponse().getContentAsString())
                .get("assertionToken").asString();

        MvcResult exchanged = mockMvc.perform(post("/api/auth/sso/exchange")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"assertionToken\":\"" + assertionToken + "\"}"))
                .andExpect(status().isOk()).andReturn();
        assertThat(mapper.readTree(exchanged.getResponse().getContentAsString()).get("authMethod").asString())
                .isEqualTo("SSO");

        // 2. Replaying the exact same SSO assertion must return 409 CONFLICT
        mockMvc.perform(post("/api/auth/sso/exchange")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"assertionToken\":\"" + assertionToken + "\"}"))
                .andExpect(status().isConflict());

        // 3. Request Email OTP & verify 1-time consumption + replay rejection
        MvcResult otpReq = mockMvc.perform(post("/api/auth/otp/request")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"operator01@example.invalid\",\"purpose\":\"EMAIL_LOGIN\"}"))
                .andExpect(status().isOk()).andReturn();
        String mockCode = mapper.readTree(otpReq.getResponse().getContentAsString()).get("mockInboxCode").asString();
        assertThat(mockCode).hasSize(6);

        // Immediate resend within 60s must be blocked with 429
        mockMvc.perform(post("/api/auth/otp/request")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"operator01@example.invalid\",\"purpose\":\"EMAIL_LOGIN\"}"))
                .andExpect(status().isTooManyRequests());

        // Valid OTP verifies cleanly
        MvcResult otpOk = mockMvc.perform(post("/api/auth/otp/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"operator01@example.invalid\",\"purpose\":\"EMAIL_LOGIN\",\"code\":\"" + mockCode + "\"}"))
                .andExpect(status().isOk()).andReturn();
        assertThat(mapper.readTree(otpOk.getResponse().getContentAsString()).get("authMethod").asString())
                .isEqualTo("EMAIL_OTP");

        // Reusing the same OTP must be rejected
        mockMvc.perform(post("/api/auth/otp/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"operator01@example.invalid\",\"purpose\":\"EMAIL_LOGIN\",\"code\":\"" + mockCode + "\"}"))
                .andExpect(status().isUnauthorized());
    }
}
