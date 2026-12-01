package com.aicallcrm.crm.contact;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;

import com.jayway.jsonpath.JsonPath;

/** The customisation base: stages each customer names, the logo and login wording, and starter packs. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class CustomisationIntegrationTest {

    private static final AtomicInteger SEQ = new AtomicInteger(91000);
    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 0x0d, 0x0a, 0x1a, 0x0a, 0, 0, 0, 0x0d};

    @Autowired
    MockMvc mvc;

    @Test
    void customStagesCanBeAddedUsedAndRemoved() throws Exception {
        String admin = login();
        String label = "Visited " + SEQ.incrementAndGet();
        String body = "{\"label\":\"" + label + "\",\"color\":\"#7c3aed\",\"category\":\"OPEN\"}";

        String stage = mvc.perform(auth(post("/api/stages"), admin).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String key = JsonPath.read(stage, "$.key");
        long stageId = ((Number) JsonPath.read(stage, "$.id")).longValue();
        assertThat(key).startsWith("VISITED_");
        // Same name again: the existing stage comes back, no duplicate.
        mvc.perform(auth(post("/api/stages"), admin).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(jsonPath("$.id").value(stageId));

        long contact = id(mvc.perform(auth(post("/api/contacts"), admin).contentType(MediaType.APPLICATION_JSON)
                .content("{\"fullName\":\"Stage Test\",\"phone\":\"" + phone() + "\"}")).andExpect(status().isCreated()).andReturn());
        mvc.perform(auth(post("/api/contacts/" + contact + "/status"), admin).contentType(MediaType.APPLICATION_JSON)
                .content("{\"status\":\"NO_SUCH_STAGE\"}")).andExpect(status().isBadRequest());
        mvc.perform(auth(post("/api/contacts/" + contact + "/status"), admin).contentType(MediaType.APPLICATION_JSON)
                .content("{\"status\":\"" + key + "\"}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value(key));
        // The timeline speaks the customer's words, not the key.
        mvc.perform(auth(get("/api/contacts/" + contact + "/activities"), admin))
                .andExpect(jsonPath("$[0].outcome").value("New → " + label));
        mvc.perform(auth(get("/api/contacts").param("status", key), admin)).andExpect(jsonPath("$.totalItems").value(1));
        mvc.perform(auth(get("/api/dashboard"), admin)).andExpect(jsonPath("$.contactsByStatus." + key).value(1));

        // Built-in stages can be renamed but never deleted: the AI agent relies on them.
        long newStage = stageId("NEW", admin);
        mvc.perform(auth(delete("/api/stages/" + newStage), admin)).andExpect(status().isConflict());
        // A stage with contacts needs somewhere to move them.
        mvc.perform(auth(delete("/api/stages/" + stageId), admin)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(Matchers.containsString("Choose a stage")));
        mvc.perform(auth(delete("/api/stages/" + stageId).param("moveTo", "INTERESTED"), admin)).andExpect(status().isOk());
        mvc.perform(auth(get("/api/contacts/" + contact), admin)).andExpect(jsonPath("$.status").value("INTERESTED"));
    }

    @Test
    void onlyTheAdminChangesStagesAndTheOrderListsEveryStage() throws Exception {
        String admin = login();
        String manager = login(user(admin, "MANAGER"));
        mvc.perform(auth(get("/api/stages"), manager)).andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.key == 'DO_NOT_CALL')].builtIn").value(Matchers.hasItem(true)));
        mvc.perform(auth(post("/api/stages"), manager).contentType(MediaType.APPLICATION_JSON)
                .content("{\"label\":\"Nope\",\"color\":\"#7c3aed\",\"category\":\"OPEN\"}")).andExpect(status().isForbidden());

        List<Integer> ids = JsonPath.read(mvc.perform(auth(get("/api/stages"), admin)).andReturn().getResponse()
                .getContentAsString(), "$[*].id");
        mvc.perform(auth(put("/api/stages/order"), admin).contentType(MediaType.APPLICATION_JSON)
                .content("{\"ids\":" + ids.subList(1, ids.size()) + "}")).andExpect(status().isBadRequest());
        List<Integer> reversed = new java.util.ArrayList<>(ids);
        java.util.Collections.reverse(reversed);
        mvc.perform(auth(put("/api/stages/order"), admin).contentType(MediaType.APPLICATION_JSON)
                .content("{\"ids\":" + reversed + "}")).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(reversed.get(0)));
        mvc.perform(auth(put("/api/stages/order"), admin).contentType(MediaType.APPLICATION_JSON)
                .content("{\"ids\":" + ids + "}")).andExpect(status().isOk());

        // Renaming a built-in stage keeps its meaning (category) for reports and the AI agent.
        long dnc = stageId("DO_NOT_CALL", admin);
        mvc.perform(auth(put("/api/stages/" + dnc), admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"label\":\"Never call\",\"color\":\"#dc2626\",\"category\":\"WON\"}"))
                .andExpect(jsonPath("$.label").value("Never call")).andExpect(jsonPath("$.category").value("LOST"));
        mvc.perform(auth(put("/api/stages/" + dnc), admin).contentType(MediaType.APPLICATION_JSON)
                .content("{\"label\":\"Do not call\",\"color\":\"#dc2626\",\"category\":\"LOST\"}")).andExpect(status().isOk());
    }

    @Test
    void logoAndLoginWordingAreShownBeforeSignIn() throws Exception {
        String admin = login();
        mvc.perform(get("/api/public/branding")).andExpect(jsonPath("$.features").value(Matchers.hasItem("AI_CALLS")));

        // Only real images: a script disguised as a PNG is refused.
        mvc.perform(auth(multipart("/api/settings/logo").file(new MockMultipartFile("file", "logo.svg", "image/png",
                "<svg onload=alert(1)>".getBytes())), admin)).andExpect(status().isBadRequest());
        mvc.perform(auth(multipart("/api/settings/logo").file(new MockMultipartFile("file", "big.png", "image/png",
                new byte[400 * 1024])), admin)).andExpect(status().isBadRequest());
        String manager = login(user(admin, "MANAGER"));
        mvc.perform(auth(multipart("/api/settings/logo").file(new MockMultipartFile("file", "logo.png", "image/png", PNG)),
                manager)).andExpect(status().isForbidden());

        String logoUrl = JsonPath.read(mvc.perform(auth(multipart("/api/settings/logo")
                        .file(new MockMultipartFile("file", "logo.png", "image/png", PNG)), admin))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.logoUrl");
        assertThat(logoUrl).startsWith("/api/public/logo?v=");
        mvc.perform(get("/api/public/logo")).andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CONTENT_TYPE, "image/png"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(content().bytes(PNG));
        mvc.perform(auth(delete("/api/settings/logo"), admin)).andExpect(jsonPath("$.logoUrl").doesNotExist());
        mvc.perform(get("/api/public/logo")).andExpect(status().isNotFound());

        String current = mvc.perform(get("/api/public/branding")).andReturn().getResponse().getContentAsString();
        String body = """
                {"companyName":"%s","agentName":"%s","brandColor":"%s","contactLabel":"%s",
                 "loginHeadline":"Every patient called on time","loginText":"Sign in to see today's calls."}"""
                .formatted(JsonPath.read(current, "$.companyName"), JsonPath.read(current, "$.agentName"),
                        JsonPath.read(current, "$.brandColor"), JsonPath.read(current, "$.contactLabel"));
        mvc.perform(auth(put("/api/settings/branding"), admin).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk());
        mvc.perform(get("/api/public/branding")).andExpect(jsonPath("$.loginHeadline").value("Every patient called on time"));
    }

    @Test
    void starterPacksOnlyAddAndCanBeLoadedTwice() throws Exception {
        String admin = login();
        mvc.perform(auth(get("/api/settings/packs"), admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$[*].id").value(Matchers.hasItems("clinic", "finance", "real_estate", "education",
                        "insurance")));
        String manager = login(user(admin, "MANAGER"));
        mvc.perform(auth(post("/api/settings/packs/finance/apply"), manager)).andExpect(status().isForbidden());
        mvc.perform(auth(post("/api/settings/packs/nope/apply"), admin)).andExpect(status().isNotFound());

        mvc.perform(auth(post("/api/settings/packs/finance/apply"), admin)).andExpect(status().isOk());
        // A second load finds everything already there and adds nothing.
        mvc.perform(auth(post("/api/settings/packs/finance/apply"), admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$.stagesAdded").value(0)).andExpect(jsonPath("$.fieldsAdded").value(0))
                .andExpect(jsonPath("$.scriptsAdded").value(0)).andExpect(jsonPath("$.faqsAdded").value(0));

        mvc.perform(auth(get("/api/stages"), admin)).andExpect(jsonPath("$[*].label").value(Matchers.hasItem("Promised to pay")));
        // The identity question is "Account number": asking for a "loan account number" told whoever answered that
        // there is a loan.
        mvc.perform(auth(get("/api/fields"), admin))
                .andExpect(jsonPath("$[?(@.key == 'account_number')].verifyWith").value(Matchers.hasItem(true)))
                .andExpect(jsonPath("$[?(@.key == 'account_number')].agentAccess").value(Matchers.hasItem("NONE")));
        mvc.perform(auth(get("/api/voice/scripts/identity-warnings"), admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$").value(Matchers.not(Matchers.hasItem(Matchers.containsStringIgnoringCase(
                        "account number\", so whoever answers")))));

        // A lead list's own headings fill the pack's fields ("Loan Account No" is the account number, "DOB" the date
        // of birth). New columns that look private are never sent to the AI. Row 3 has an EMI but neither identity
        // answer, so the AI could check only the name: the import says so. Row 4 has one answer, row 5 the other.
        String phone = phone();
        MockMultipartFile sheet = new MockMultipartFile("file", "borrowers.csv", "text/csv", ("Customer Name,Mobile No,"
                + "Loan Account No,DOB,EMI,EMI Due Date,PAN,Spouse Name\n"
                + "Asha Menon," + phone + ",LN20417,1985-03-12,8500,2026-12-10,ABCDE1234F,Ravi Menon\n"
                + "Ravi Kumar," + phone() + ",,,4000,2026-12-12,,\n"
                + "Meena Das," + phone() + ",LN30011,,5200,,,\n"
                + "Joseph Paul," + phone() + ",,1979-07-01,6100,,,\n")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String preview = mvc.perform(multipart("/api/contacts/import/preview").file(sheet)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.suggested['Customer Name']").value("name"))
                .andExpect(jsonPath("$.suggested['Mobile No']").value("phone"))
                .andExpect(jsonPath("$.suggested['Loan Account No']").value("field:account_number"))
                .andExpect(jsonPath("$.suggested['DOB']").value("field:date_of_birth"))
                .andExpect(jsonPath("$.suggested['EMI']").value("field:emi_amount"))
                .andExpect(jsonPath("$.suggested['EMI Due Date']").value("field:due_date"))
                .andExpect(jsonPath("$.suggested['PAN']").value("new:TEXT"))
                .andExpect(jsonPath("$.suggested['Spouse Name']").value("new:TEXT"))
                .andReturn().getResponse().getContentAsString();
        java.util.Map<String, String> guessed = JsonPath.read(preview, "$.suggested");
        String mapping = guessed.entrySet().stream().map(e -> "\"" + e.getKey() + "\":\"" + e.getValue() + "\"")
                .reduce((a, b) -> a + "," + b).orElse("");
        MockMultipartFile options = new MockMultipartFile("options", "", "application/json",
                ("{\"mapping\":{" + mapping + "},\"updateExisting\":false,\"aiCallConsent\":false,"
                        + "\"recordingConsent\":false}").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        mvc.perform(multipart("/api/contacts/import").file(sheet).file(options)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.created").value(4))
                // Other tests' "Ask to confirm" fields may be named too.
                .andExpect(jsonPath("$.warnings").value(Matchers.containsInAnyOrder(Matchers.allOf(
                        Matchers.startsWith("1 person in this file has no "), Matchers.containsString("Account number"),
                        Matchers.containsString("Date of birth"), Matchers.endsWith(", so the AI agent can check who they"
                                + " are only by their full name (row 3). Fill it in before they are called.")),
                        Matchers.equalTo("New fields kept away from the AI agent, because they look private: PAN,"
                                + " Spouse Name. Change that in Custom fields only if the agent truly needs one."))));
        mvc.perform(auth(get("/api/contacts").param("q", phone), admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].fields.account_number").value("LN20417"))
                .andExpect(jsonPath("$.items[0].fields.date_of_birth").value("1985-03-12"))
                .andExpect(jsonPath("$.items[0].fields.emi_amount").value("8500"))
                .andExpect(jsonPath("$.items[0].fields.due_date").value("2026-12-10"));
        mvc.perform(auth(get("/api/fields"), admin))
                .andExpect(jsonPath("$[?(@.key == 'pan')].agentAccess").value(Matchers.contains("NONE")))
                .andExpect(jsonPath("$[?(@.key == 'spouse_name')].agentAccess").value(Matchers.contains("NONE")));
        // Scripts arrive as drafts and answers switched off: both still have [placeholders] to fill in.
        mvc.perform(auth(get("/api/voice/scripts"), admin))
                .andExpect(jsonPath("$[?(@.name == 'EMI due reminder')].approved").value(Matchers.hasItem(false)))
                .andExpect(jsonPath("$[?(@.name == 'EMI due reminder')].systemPrompt").value(
                        Matchers.hasItem(Matchers.containsString("never threaten"))));
        mvc.perform(auth(get("/api/faq"), admin))
                .andExpect(jsonPath("$[?(@.question == 'How can I pay my EMI?')].active").value(Matchers.hasItem(false)));
        mvc.perform(get("/api/public/branding")).andExpect(jsonPath("$.industryPack").value("finance"));

        // Insurance checks identity by the date of birth: asking for a "policy number" says there is a policy.
        mvc.perform(auth(post("/api/settings/packs/insurance/apply"), admin)).andExpect(status().isOk());
        mvc.perform(auth(get("/api/fields"), admin))
                .andExpect(jsonPath("$[?(@.key == 'policy_number')].verifyWith").value(Matchers.contains(false)))
                .andExpect(jsonPath("$[?(@.key == 'policy_number')].agentAccess").value(Matchers.contains("NONE")))
                .andExpect(jsonPath("$[?(@.key == 'date_of_birth')].verifyWith").value(Matchers.contains(true)));
        mvc.perform(auth(get("/api/voice/scripts/identity-warnings"), admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$").value(Matchers.not(Matchers.hasItem(Matchers.containsStringIgnoringCase(
                        "asks for \"policy number\"")))));
    }

    @Test
    void aContactAddedByHandWithNoIdentityAnswerIsFlagged() throws Exception {
        String admin = login();
        int n = SEQ.incrementAndGet();
        String member = key(admin, "{\"label\":\"Member code " + n + "\",\"fieldType\":\"TEXT\","
                + "\"agentAccess\":\"NONE\",\"verifyWith\":true,\"sortOrder\":5,\"active\":true}");
        String due = key(admin, "{\"label\":\"Dues " + n + "\",\"fieldType\":\"TEXT\","
                + "\"agentAccess\":\"AFTER_VERIFY\",\"verifyWith\":false,\"sortOrder\":6,\"active\":true}");
        String phone = phone();
        // A detail kept for after the check, and nothing to check with: the right full name would be enough.
        long id = id(mvc.perform(auth(post("/api/contacts"), admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fullName\":\"Hand Entered\",\"phone\":\"" + phone + "\",\"fields\":{\"" + due
                                + "\":\"4,000\"}}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.identityWarning").value(Matchers.allOf(
                        Matchers.startsWith("No "), Matchers.containsString("Member code " + n),
                        Matchers.endsWith("only by their full name before it shares their details. Fill one in "
                                + "before they are called."))))
                .andReturn());
        mvc.perform(auth(get("/api/contacts/" + id), admin))
                .andExpect(jsonPath("$.identityWarning").value(Matchers.containsString("Member code " + n)));
        // Filling the answer in removes the warning.
        mvc.perform(auth(put("/api/contacts/" + id), admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fullName\":\"Hand Entered\",\"phone\":\"" + phone + "\",\"fields\":{\"" + due
                                + "\":\"4,000\",\"" + member + "\":\"MC-" + n + "\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.identityWarning").value(Matchers.nullValue()));
        // Nothing kept for after the check: there is nothing the name alone would unlock.
        mvc.perform(auth(post("/api/contacts"), admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fullName\":\"No Details\",\"phone\":\"" + phone() + "\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.identityWarning").value(Matchers.nullValue()));
    }

    private String key(String admin, String field) throws Exception {
        return JsonPath.read(mvc.perform(auth(post("/api/fields"), admin).contentType(MediaType.APPLICATION_JSON)
                .content(field)).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(), "$.key");
    }

    @Test
    void theNeetCounsellingPackIsListedFirstAndKeepsPrivateDetailsPrivate() throws Exception {
        String admin = login();
        mvc.perform(auth(get("/api/settings/packs"), admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value("neet_counselling"))
                .andExpect(jsonPath("$[0].contactLabel").value("Student"));
        mvc.perform(auth(post("/api/settings/packs/neet_counselling/apply"), admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$.stagesAdded").value(5)).andExpect(jsonPath("$.fieldsAdded").value(13))
                .andExpect(jsonPath("$.scriptsAdded").value(5)).andExpect(jsonPath("$.faqsAdded").value(6));
        // The identity question names no reason: whoever answers hears "roll number", not "NEET".
        mvc.perform(auth(get("/api/voice/scripts/identity-warnings"), admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$").value(Matchers.not(Matchers.hasItem(Matchers.containsStringIgnoringCase(
                        "roll number")))));
        mvc.perform(auth(get("/api/stages"), admin)).andExpect(jsonPath("$[*].label").value(
                Matchers.hasItems("Counselling session booked", "Seat allotted", "Admitted")));
        // The roll number proves who is speaking but is never said; category and state are never sent to the AI;
        // score, rank and the deadlines only once the caller has proved who they are.
        mvc.perform(auth(get("/api/fields"), admin))
                .andExpect(jsonPath("$[?(@.key == 'roll_number')].verifyWith").value(Matchers.hasItem(true)))
                .andExpect(jsonPath("$[?(@.key == 'roll_number')].agentAccess").value(Matchers.hasItem("NONE")))
                .andExpect(jsonPath("$[?(@.key == 'category')].agentAccess").value(Matchers.hasItem("NONE")))
                .andExpect(jsonPath("$[?(@.key == 'domicile_state')].agentAccess").value(Matchers.hasItem("NONE")))
                .andExpect(jsonPath("$[?(@.key == 'neet_score')].agentAccess").value(Matchers.hasItem("AFTER_VERIFY")))
                .andExpect(jsonPath("$[?(@.key == 'neet_all_india_rank')].agentAccess").value(Matchers.hasItem("AFTER_VERIFY")))
                .andExpect(jsonPath("$[?(@.key == 'choice_filling_deadline')].fieldType").value(Matchers.hasItem("DATE")));
        // Drafts to approve, answers switched off: both still hold [placeholders] only MedRank can fill in.
        mvc.perform(auth(get("/api/voice/scripts"), admin))
                .andExpect(jsonPath("$[?(@.name == 'Counselling round reminder')].approved").value(Matchers.hasItem(false)))
                .andExpect(jsonPath("$[?(@.name == 'NEET enquiry follow-up')].systemPrompt").value(
                        Matchers.hasItem(Matchers.containsString("Never promise or predict a seat"))));
        mvc.perform(auth(get("/api/faq"), admin))
                .andExpect(jsonPath("$[?(@.question == 'Can you guarantee a seat?')].active").value(Matchers.hasItem(false)));
        mvc.perform(get("/api/public/branding")).andExpect(jsonPath("$.industryPack").value("neet_counselling"));

        // A lead list's own headings find the pack's fields, so the roll number fills the field the identity check
        // uses, and the parent's name and the category stay away from the AI. A NEET PG rank never goes into the
        // NEET UG rank field; a second parent column becomes a field of its own rather than overwrite the first.
        String phone = phone();
        // Row 3 has a private detail but no roll number: the import says so. Row 4 has nothing private to protect.
        // Row 5's only detail is in a field this import makes, which starts as private: it counts too.
        // A new column that looks private (an Aadhaar number, a family member's name) is never sent to the AI.
        MockMultipartFile sheet = new MockMultipartFile("file", "students.csv", "text/csv", ("Student Name,Mobile No,"
                + "NEET Roll No.,Father's Name,Mother Name,Caste Category,NEET AIR,NEET PG Rank,Preferred Course,Round,"
                + "Aadhaar No\n"
                + "Priya Raman," + phone + ",NR4417,Raman K,Lakshmi R,OBC,15230,8100,MBBS,Round 2,456789012345\n"
                + "Arun Das," + phone() + ",,,,GEN,22010,,BDS,,\n"
                + "Meera Iyer," + phone() + ",,,,OBC,,,,,\n"
                + "Kiran Rao," + phone() + ",,,,,,9050,,,\n")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String preview = mvc.perform(multipart("/api/contacts/import/preview").file(sheet)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.suggested['Student Name']").value("name"))
                .andExpect(jsonPath("$.suggested['Mobile No']").value("phone"))
                .andExpect(jsonPath("$.suggested['NEET Roll No.']").value("field:roll_number"))
                .andExpect(jsonPath("$.suggested[\"Father's Name\"]").value("field:parent_name"))
                .andExpect(jsonPath("$.suggested['Mother Name']").value("new:TEXT"))
                .andExpect(jsonPath("$.suggested['Caste Category']").value("field:category"))
                .andExpect(jsonPath("$.suggested['NEET AIR']").value("field:neet_all_india_rank"))
                .andExpect(jsonPath("$.suggested['NEET PG Rank']").value("new:NUMBER"))
                .andExpect(jsonPath("$.suggested['Preferred Course']").value("field:course_wanted"))
                .andExpect(jsonPath("$.suggested['Round']").value("field:counselling_round"))
                .andExpect(jsonPath("$.suggested['Aadhaar No']").value("new:TEXT"))
                .andReturn().getResponse().getContentAsString();
        java.util.Map<String, String> guessed = JsonPath.read(preview, "$.suggested");
        String mapping = guessed.entrySet().stream().map(e -> "\"" + e.getKey().replace("\"", "\\\"") + "\":\""
                + e.getValue() + "\"").reduce((a, b) -> a + "," + b).orElse("");
        MockMultipartFile options = new MockMultipartFile("options", "", "application/json",
                ("{\"mapping\":{" + mapping + "},\"updateExisting\":false,\"aiCallConsent\":false,"
                        + "\"recordingConsent\":false}").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        mvc.perform(multipart("/api/contacts/import").file(sheet).file(options)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.created").value(4))
                // Other tests' "Ask to confirm" fields may be named too ("no Policy Number or Roll number").
                .andExpect(jsonPath("$.warnings").value(Matchers.containsInAnyOrder(Matchers.allOf(
                        Matchers.startsWith("2 people in this file have no "), Matchers.containsString("Roll number"),
                        Matchers.endsWith(", so the AI agent can check who they are only by their full name (rows 3, 5)."
                                + " Fill it in before they are called.")),
                        Matchers.equalTo("New fields kept away from the AI agent, because they look private: Mother Name,"
                                + " Aadhaar No. Change that in Custom fields only if the agent truly needs one."))));
        mvc.perform(auth(get("/api/fields"), admin))
                .andExpect(jsonPath("$[?(@.key == 'aadhaar_no')].agentAccess").value(Matchers.contains("NONE")))
                .andExpect(jsonPath("$[?(@.key == 'mother_name')].agentAccess").value(Matchers.contains("NONE")))
                .andExpect(jsonPath("$[?(@.key == 'neet_pg_rank')].agentAccess").value(Matchers.contains("AFTER_VERIFY")));
        mvc.perform(auth(get("/api/contacts").param("q", phone), admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].fields.roll_number").value("NR4417"))
                .andExpect(jsonPath("$.items[0].fields.parent_name").value("Raman K"))
                .andExpect(jsonPath("$.items[0].fields.category").value("OBC"))
                .andExpect(jsonPath("$.items[0].fields.neet_all_india_rank").value("15230"))
                .andExpect(jsonPath("$.items[0].fields.neet_pg_rank").value("8100"))
                .andExpect(jsonPath("$.items[0].fields.course_wanted").value("MBBS"));
    }

    // ------------------------------------------------------------------ helpers

    private long stageId(String key, String token) throws Exception {
        List<Integer> ids = JsonPath.read(mvc.perform(auth(get("/api/stages"), token)).andReturn().getResponse()
                .getContentAsString(), "$[?(@.key == '" + key + "')].id");
        return ids.get(0);
    }

    private static String phone() {
        return "9" + String.format("%09d", SEQ.incrementAndGet());
    }

    private String user(String adminToken, String role) throws Exception {
        String email = role.toLowerCase() + SEQ.incrementAndGet() + "@custom.test";
        mvc.perform(auth(post("/api/users"), adminToken).contentType(MediaType.APPLICATION_JSON).content("""
                {"fullName":"%s user","email":"%s","role":"%s","password":"StaffPass123!"}""".formatted(role, email, role)))
                .andExpect(status().isCreated());
        return email;
    }

    private String login() throws Exception {
        return login("admin@test.local", "AdminPass123!");
    }

    private String login(String email) throws Exception {
        return login(email, "StaffPass123!");
    }

    private String login(String email, String password) throws Exception {
        MvcResult r = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk()).andReturn();
        return JsonPath.read(r.getResponse().getContentAsString(), "$.accessToken");
    }

    private static MockHttpServletRequestBuilder auth(MockHttpServletRequestBuilder b, String token) {
        return b.header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
    }

    private static MockMultipartHttpServletRequestBuilder auth(MockMultipartHttpServletRequestBuilder b, String token) {
        b.header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
        return b;
    }

    private static long id(MvcResult r) throws Exception {
        return ((Number) JsonPath.read(r.getResponse().getContentAsString(), "$.id")).longValue();
    }
}
