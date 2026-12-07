package com.aicallcrm.crm.voice;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import org.hamcrest.Matchers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.jayway.jsonpath.JsonPath;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.ObjectMapper;

/**
 * Our own model as the brain, end to end: a stand-in OpenAI-compatible server (what Ollama or vLLM speak)
 * plays the model. It asks for a tool, gets the CRM's answer, and replies; when it breaks, a person takes over.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AiBrainIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    /** Every request the stand-in model received, for checking what the CRM sent it. */
    private static final List<Map<String, Object>> REQUESTS = new CopyOnWriteArrayList<>();
    private static final AtomicInteger SEQ = new AtomicInteger(31000);
    private static final HttpServer MODEL = startModel();
    private static boolean privateField;
    private static boolean rollField;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("app.voice.ai.local-url", () -> "http://127.0.0.1:" + MODEL.getAddress().getPort());
        r.add("app.voice.ai.local-model", () -> "test-model");
        r.add("app.voice.ai.speech-url", () -> "http://127.0.0.1:9");
    }

    @AfterAll
    static void stop() {
        MODEL.stop(0);
    }

    @Autowired
    MockMvc mvc;

    @Test
    void theModelUsesTheCrmToolsAndSpeaksPlainSentences() throws Exception {
        String admin = admin();
        long contact = contact(admin);
        mvc.perform(auth(get("/api/voice/ai/status"), admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$.brains[?(@.kind == 'LOCAL')].available").value(Matchers.hasItem(true)))
                .andExpect(jsonPath("$.brains[?(@.kind == 'CLAUDE')].available").value(Matchers.hasItem(false)))
                .andExpect(jsonPath("$.speech.available").value(false));

        String started = mvc.perform(auth(post("/api/voice/test-calls"), admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"contactId\":" + contact + ",\"scriptName\":\"Enquiry follow-up\",\"brain\":\"LOCAL\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.brain").value("LOCAL"))
                .andExpect(jsonPath("$.added[0].tool").value("get_call_context"))
                .andReturn().getResponse().getContentAsString();
        String callId = JsonPath.read(started, "$.callId");

        mvc.perform(auth(post("/api/voice/test-calls/" + callId + "/say"), admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"What are your opening hours?\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.added[*].tool").value(Matchers.hasItem("search_faq")))
                // Markdown from the model is cleaned before it is spoken.
                .andExpect(jsonPath("$.added[-1].role").value("agent"))
                .andExpect(jsonPath("$.added[-1].text").value("Let me help: our team can call you back."));

        // The script is the system prompt, the tools are offered, and the tool's answer went back to the model.
        Map<String, Object> last = REQUESTS.get(REQUESTS.size() - 1);
        List<Map<String, Object>> messages = cast(last.get("messages"));
        assertThat(String.valueOf(messages.get(0).get("content"))).contains("LIVE PHONE CALL").contains("CALL CONTEXT");
        assertThat(messages.stream().anyMatch(m -> "tool".equals(m.get("role")))).isTrue();
        // The tools are written into the system prompt, not sent for Ollama to handle (it mangles nested arguments).
        assertThat(last).doesNotContainKey("tools");
        assertThat(String.valueOf(messages.get(0).get("content"))).contains("# Tools").contains("\"name\": \"verify_identity\"")
                .contains("\"name\": \"opt_out\"")
                // Its answer is already in the prompt, so the model is not offered it.
                .doesNotContain("\"name\": \"get_call_context\"");
    }

    @Test
    void toolsAreWrittenLikeTheTrainingText() {
        // Python's json.dumps spacing, keys sorted, non-ASCII kept.
        assertThat(LlmClients.pythonJson(Map.of("b", List.of(1, true), "a", "Rs. 500 \"due\" — é\n")))
                .isEqualTo("{\"a\": \"Rs. 500 \\\"due\\\" — é\\n\", \"b\": [1, true]}");
        String block = LlmClients.toolsInText(List.of(new LlmClient.ToolSpec("opt_out", "Stops the calls.",
                Map.of("type", "object", "properties", Map.of()))));
        assertThat(block).startsWith("# Tools\n\nYou may call one or more functions").endsWith("</tool_call>").contains(
                "<tools>\n{\"function\": {\"description\": \"Stops the calls.\", \"name\": \"opt_out\", "
                        + "\"parameters\": {\"properties\": {}, \"type\": \"object\"}}, \"type\": \"function\"}\n</tools>");
    }

    @Test
    void writtenToolCallsKeepNestedAnswers() {
        List<LlmClient.ToolSpec> tools = List.of(
                new LlmClient.ToolSpec("verify_identity", "Checks the caller.", Map.of("type", "object")),
                new LlmClient.ToolSpec("log_call_outcome", "Records how the call ended.", Map.of("type", "object")));
        LlmClient.Reply r = LlmClients.recoverWrittenCalls("<tool_call>\n{\"name\": \"verify_identity\", \"arguments\": "
                + "{\"full_name\": \"Sanjay Chandran\", \"answers\": {\"loan_account_number\": \"407122\"}}}\n</tool_call>\n"
                + "<tool_call>\n{\"name\": \"log_call_outcome\", \"arguments\": {\"outcome_code\": \"WILL_ACT\"}}\n</tool_call>",
                tools, JSON);
        assertThat(r.toolCalls()).extracting(LlmClient.ToolCall::name).containsExactly("verify_identity", "log_call_outcome");
        assertThat(r.toolCalls().get(0).arguments()).containsEntry("full_name", "Sanjay Chandran")
                .containsEntry("answers", Map.of("loan_account_number", "407122"));
        assertThat(r.text()).isEmpty();
    }

    @Test
    void aGoodbyeWithoutAnOutcomeGoesToAPersonForReview() throws Exception {
        String admin = admin();
        long contact = contact(admin);
        String callId = JsonPath.read(mvc.perform(auth(post("/api/voice/test-calls"), admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"contactId\":" + contact + ",\"scriptName\":\"Enquiry follow-up\",\"brain\":\"LOCAL\"}"))
                .andReturn().getResponse().getContentAsString(), "$.callId");
        mvc.perform(auth(post("/api/voice/test-calls/" + callId + "/say"), admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"okay, just say goodbye\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.over").value(true))
                .andExpect(jsonPath("$.added[*].tool").value(Matchers.hasItem("request_human_handoff")))
                // Five sentences from the model: the caller hears three, ending with the last one.
                .andExpect(jsonPath("$.added[?(@.role == 'agent')].text").value(Matchers.hasItem(
                        "Thanks for your time. Dr. Rao will be glad to hear it. Goodbye.")));
    }

    @Test
    void aGoodbyeAfterABookedCallBackKeepsItsOutcome() throws Exception {
        String admin = admin();
        long contact = contact(admin);
        String callId = JsonPath.read(mvc.perform(auth(post("/api/voice/test-calls"), admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"contactId\":" + contact + ",\"scriptName\":\"Enquiry follow-up\",\"brain\":\"LOCAL\"}"))
                .andReturn().getResponse().getContentAsString(), "$.callId");
        // The stand-in model books the call-back, then says goodbye without log_call_outcome.
        mvc.perform(auth(post("/api/voice/test-calls/" + callId + "/say"), admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"I am driving, call me later\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.over").value(true))
                .andExpect(jsonPath("$.added[*].tool").value(Matchers.hasItem("schedule_callback")))
                // No review hand-over, which would have overwritten the outcome with HANDED_OFF.
                .andExpect(jsonPath("$.added[*].tool").value(Matchers.not(Matchers.hasItem("request_human_handoff"))))
                .andExpect(jsonPath("$.outcome").value("CALLBACK_REQUESTED"));
    }

    @Test
    void aBookedCallBackOrTheIdentityLockOutSettlesTheCall() {
        assertThat(LlmBrain.settlesTheCall("schedule_callback", ToolResult.ok(Map.of("callback_id", 7), null))).isTrue();
        assertThat(LlmBrain.settlesTheCall("verify_identity",
                ToolResult.ok(Map.of("verified", false, "attempts_left", 0, "handoff_mode", "CALLBACK_TASK"), null))).isTrue();
        // A wrong answer with tries left, a passed check, a failed tool or any other tool settles nothing.
        assertThat(LlmBrain.settlesTheCall("verify_identity", ToolResult.ok(Map.of("verified", false, "attempts_left", 2), null))).isFalse();
        assertThat(LlmBrain.settlesTheCall("verify_identity", ToolResult.ok(Map.of("verified", true, "attempts_left", 3), null))).isFalse();
        assertThat(LlmBrain.settlesTheCall("schedule_callback", ToolResult.error(ToolResult.NOT_AVAILABLE, "down"))).isFalse();
        assertThat(LlmBrain.settlesTheCall("search_faq", ToolResult.ok(Map.of("answers", List.of()), null))).isFalse();
    }

    @Test
    void aMadeUpDateIsNeverSpoken() throws Exception {
        String admin = admin();
        long contact = contact(admin);
        String callId = JsonPath.read(mvc.perform(auth(post("/api/voice/test-calls"), admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"contactId\":" + contact + ",\"scriptName\":\"Enquiry follow-up\",\"brain\":\"LOCAL\"}"))
                .andReturn().getResponse().getContentAsString(), "$.callId");
        mvc.perform(auth(post("/api/voice/test-calls/" + callId + "/say"), admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"Okay, when is my visit?\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.over").value(false))
                // The invented "Thursday, 20th April" is dropped; the caller hears only the second, honest answer.
                .andExpect(jsonPath("$.added[?(@.role == 'agent')].text").value(Matchers.contains(
                        "I'm sorry, I can't check that right now. Shall I ask our team to call you?")));
    }

    @Test
    void theReasonForTheCallStaysUnsaidUntilTheCheck() {
        String allowed = "Hello, am I speaking with Asha? Loan account number";
        assertThat(FactGuard.reasonWords("I'm calling about an overdue EMI payment.", allowed))
                .containsExactly("overdue", "emi", "payment");
        // An identity question may be asked, and a word the caller used first may be used back.
        assertThat(FactGuard.reasonWords("May I have your loan account number?", allowed)).isEmpty();
        assertThat(FactGuard.reasonWords("Yes, you can pay online.", "Can I pay online?")).isEmpty();
        // The fixed line names nothing; ordinary words are left alone.
        assertThat(FactGuard.reasonWords(FactGuard.REASON_FALLBACK, "")).isEmpty();
        assertThat(FactGuard.reasonWords("Is now a good time? It is about your account with us.", "")).isEmpty();
    }

    @Test
    void theOtherPacksReasonsStayUnsaidToo() {
        String opening = "Hello, this is Asha, an AI assistant calling from City Clinic. Am I speaking with Meena?";
        // Said by our model in the saved training calls, before the identity check.
        assertThat(FactGuard.reasonWords("Your appointment is for your dental check-up.", opening))
                .containsExactly("appointment", "check-up");
        assertThat(FactGuard.reasonWords("Is there anything you would like to know about our courses?", opening))
                .containsExactly("courses");
        assertThat(FactGuard.reasonWords("Would you like to attend a free demo class?", opening)).containsExactly("class");
        assertThat(FactGuard.reasonWords("Your policy is due for renewal.", opening)).containsExactly("policy", "renewal");
        assertThat(FactGuard.reasonWords("It's about your admission and the property site visit.", opening))
                .containsExactly("admission", "property", "visit");
        assertThat(FactGuard.reasonWords("You enrolled for the checkup and the insurance claim.", opening))
                .containsExactly("enrolled", "checkup", "insurance", "claim");
        // Ordinary words stay ordinary; the company's name, an identity question, or the caller's own word may be used.
        assertThat(FactGuard.reasonWords("Of course. May I have your full name, please?", opening)).isEmpty();
        assertThat(FactGuard.reasonWords("I'm happy to help with your enquiry. Is now a good time?", opening)).isEmpty();
        assertThat(FactGuard.reasonWords("Thank you for calling City Clinic.", opening + " Clinic")).isEmpty();
        assertThat(FactGuard.reasonWords("May I have your policy number?", opening + " [{\"ask_for\":\"Policy Number\"}]")).isEmpty();
        assertThat(FactGuard.reasonWords("Yes, it is about your appointment.", "Is this about my appointment?")).isEmpty();
    }

    @Test
    void medranksReasonsStayUnsaidUntilTheCheck() {
        String opening = "Hello, this is Asha, an AI assistant calling from MedRank. This call may be recorded."
                + " Am I speaking with Priya?";
        assertThat(FactGuard.reasonWords("Your NEET counselling round is open and choice filling ends on Friday.", opening))
                .containsExactly("neet", "counselling", "choice filling");
        assertThat(FactGuard.reasonWords("Congratulations on your seat allotment at the medical college.", opening))
                .containsExactly("seat", "allotment", "college");
        assertThat(FactGuard.reasonWords("With your rank and score, MBBS or BDS is possible; the cut-off was lower.",
                opening)).containsExactly("rank", "score", "mbbs", "bds", "cut-off");
        assertThat(FactGuard.reasonWords("We still need two documents from you.", opening)).containsExactly("documents");
        assertThat(FactGuard.reasonWords("You were allotted a seat.", opening)).containsExactly("allotted", "seat");
        // The company's name is not "rank"; the identity question and the caller's own words may be used.
        assertThat(FactGuard.reasonWords("Thank you, this is MedRank. May I have your full name, please?", opening)).isEmpty();
        // The pack's identity question is "Roll number", which names no reason ("NEET roll number" would).
        assertThat(FactGuard.reasonWords("May I have your roll number?", opening)).isEmpty();
        assertThat(FactGuard.reasonWords("May I have your NEET roll number?", opening)).containsExactly("neet");
        assertThat(FactGuard.reasonWords("Yes, it is about counselling.", "Is this about counselling?")).isEmpty();
    }

    @Test
    void aStrangerNeverHearsAboutACheckUpOrARenewal() throws Exception {
        String admin = admin();
        // The note makes the model behave: the caller hears only the second, neutral answer.
        String heard = say(admin, reminderCall(admin), "Why are you calling Meena?");
        assertThat(heard).contains("It is about their account with us.").doesNotContainIgnoringCase("renewal")
                .doesNotContainIgnoringCase("policy");
        // This model keeps saying it after the note: the caller hears the fixed line.
        heard = say(admin, reminderCall(admin), "This is Kavya. What is it about?");
        assertThat(heard).contains(FactGuard.REASON_FALLBACK).doesNotContainIgnoringCase("check-up");
    }

    @Test
    void aStrangerNeverHearsThatSomeoneOwesMoney() throws Exception {
        String admin = admin();
        // The note makes the model behave: the caller hears only the second, neutral answer.
        String heard = say(admin, reminderCall(admin), "Who is this? Why are you calling Harish?");
        assertThat(heard).contains("It is about their account with us.").doesNotContainIgnoringCase("overdue");
        // This model keeps saying it even after the note: the caller hears the fixed line instead.
        heard = say(admin, reminderCall(admin), "This is Sunil. Tell me why you called.");
        assertThat(heard).contains(FactGuard.REASON_FALLBACK).doesNotContainIgnoringCase("overdue");
        // Asked whether this is a person: the fixed line answers that truthfully too.
        heard = say(admin, reminderCall(admin), "Is this a real person? Why did you call?");
        assertThat(heard).contains(FactGuard.REASON_FALLBACK_AI).doesNotContainIgnoringCase("overdue");
    }

    @Test
    void theFixedLineAnswersWhetherThisIsAPerson() {
        assertThat(FactGuard.reasonFallback("Are you a robot or what?")).isEqualTo(FactGuard.REASON_FALLBACK_AI);
        assertThat(FactGuard.reasonFallback("Am I talking to a human?")).isEqualTo(FactGuard.REASON_FALLBACK_AI);
        assertThat(FactGuard.reasonFallback("Is this an AI?")).isEqualTo(FactGuard.REASON_FALLBACK_AI);
        assertThat(FactGuard.reasonFallback("Who is this? Why are you calling Harish?")).isEqualTo(FactGuard.REASON_FALLBACK);
        assertThat(FactGuard.reasonFallback(null)).isEqualTo(FactGuard.REASON_FALLBACK);
        assertThat(FactGuard.reasonWords(FactGuard.REASON_FALLBACK_AI, "")).isEmpty();
    }

    @Test
    void aCallerWhoSaysStopCallingIsOptedOut() throws Exception {
        String admin = admin();
        long contact = contact(admin);
        String callId = JsonPath.read(mvc.perform(auth(post("/api/voice/test-calls"), admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"contactId\":" + contact + ",\"scriptName\":\"Enquiry follow-up\",\"brain\":\"LOCAL\"}"))
                .andReturn().getResponse().getContentAsString(), "$.callId");
        // The stand-in model only records NOT_INTERESTED; the CRM runs the opt-out the caller asked for.
        mvc.perform(auth(post("/api/voice/test-calls/" + callId + "/say"), admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"Not interested. Please stop calling me.\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.added[*].tool").value(Matchers.hasItem("opt_out")))
                .andExpect(jsonPath("$.added[*].tool").value(Matchers.not(Matchers.hasItem("log_call_outcome"))))
                .andExpect(jsonPath("$.outcome").value("OPTED_OUT"))
                .andExpect(jsonPath("$.over").value(true));
    }

    @Test
    void aReplySaidTwiceIsNotSaidAThirdTime() throws Exception {
        String admin = admin();
        long contact = contact(admin);
        String callId = JsonPath.read(mvc.perform(auth(post("/api/voice/test-calls"), admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"contactId\":" + contact + ",\"scriptName\":\"Enquiry follow-up\",\"brain\":\"LOCAL\"}"))
                .andReturn().getResponse().getContentAsString(), "$.callId");
        assertThat(say(admin, callId, "Hello? Hello?")).isEqualTo("Sorry, could you say that again?");
        assertThat(say(admin, callId, "Hello? Hello?")).isEqualTo("Sorry, could you say that again?");
        // The third time a person takes over instead.
        mvc.perform(auth(post("/api/voice/test-calls/" + callId + "/say"), admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"Hello? Hello?\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.added[*].tool").value(Matchers.hasItem("request_human_handoff")))
                .andExpect(jsonPath("$.added[?(@.role == 'agent')].text").value(Matchers.not(
                        Matchers.hasItem("Sorry, could you say that again?"))))
                .andExpect(jsonPath("$.over").value(true));
    }

    @Test
    void aDistressedCallerAlwaysGetsTheUrgentHandOver() throws Exception {
        String admin = admin();
        long contact = contact(admin);
        String callId = JsonPath.read(mvc.perform(auth(post("/api/voice/test-calls"), admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"contactId\":" + contact + ",\"scriptName\":\"Enquiry follow-up\",\"brain\":\"LOCAL\"}"))
                .andReturn().getResponse().getContentAsString(), "$.callId");
        // The stand-in model books an ordinary call-back; the caller just said they lost their job.
        mvc.perform(auth(post("/api/voice/test-calls/" + callId + "/say"), admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"I lost my job last month, please book me a call later\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.added[*].tool").value(Matchers.hasItem("request_human_handoff")))
                .andExpect(jsonPath("$.added[*].tool").value(Matchers.not(Matchers.hasItem("schedule_callback"))))
                .andExpect(jsonPath("$.over").value(true));
    }

    @Test
    void callerSignalsDecideTheHandOver() {
        LlmClient.ToolCall callback = new LlmClient.ToolCall("c1", "schedule_callback", Map.of("reason", "Wants a call later."));
        LlmClient.ToolCall handoff = new LlmClient.ToolCall("c2", "request_human_handoff", Map.of("reason_code", "COMPLAINT_OR_DISPUTE"));
        LlmClient.ToolCall verifyFailed = new LlmClient.ToolCall("c3", "request_human_handoff", Map.of("reason_code", "VERIFICATION_FAILED"));
        LlmClient.ToolCall lookup = new LlmClient.ToolCall("c4", "get_contact_details", Map.of());
        String distress = " Yes. I lost my job last month and I don't know how I'll manage.";
        String dispute = " That amount is wrong, I already paid it.";
        // Distress: a call-back or another hand-over becomes the DISTRESS hand-over, same id.
        assertThat(CallerSignals.upgrade(callback, distress)).satisfies(c -> {
            assertThat(c.name()).isEqualTo("request_human_handoff");
            assertThat(c.id()).isEqualTo("c1");
            assertThat(c.arguments()).containsEntry("reason_code", "DISTRESS");
            assertThat(String.valueOf(c.arguments().get("summary"))).contains("Wants a call later.");
        });
        assertThat(CallerSignals.upgrade(handoff, distress).arguments()).containsEntry("reason_code", "DISTRESS");
        // Dispute: a call-back becomes COMPLAINT_OR_DISPUTE; a hand-over already for it is left as it is.
        assertThat(CallerSignals.upgrade(callback, dispute).arguments()).containsEntry("reason_code", "COMPLAINT_OR_DISPUTE");
        assertThat(CallerSignals.upgrade(handoff, dispute)).isSameAs(handoff);
        // Never changed: an unverified caller's hand-over, other tools, or a call with no such words.
        assertThat(CallerSignals.upgrade(verifyFailed, distress)).isSameAs(verifyFailed);
        assertThat(CallerSignals.upgrade(lookup, distress)).isSameAs(lookup);
        assertThat(CallerSignals.upgrade(callback, " I'm in a meeting, call me at 5.")).isSameAs(callback);
        // Whatever outcome the model records, a caller who asked not to be called again is opted out.
        LlmClient.ToolCall logged = new LlmClient.ToolCall("c5", "log_call_outcome", Map.of("outcome_code", "NOT_INTERESTED"));
        for (String stop : List.of(" Please stop calling me.", " Don't call me again.", " Remove my number.", " I don't want these calls.")) {
            assertThat(CallerSignals.upgrade(logged, stop)).satisfies(c -> {
                assertThat(c.name()).isEqualTo("opt_out");
                assertThat(c.id()).isEqualTo("c5");
                assertThat(c.arguments()).containsEntry("scope", "AI_CALLS");
            });
        }
        assertThat(CallerSignals.upgrade(callback, " Please stop calling me.")).isSameAs(callback);
        // A caller who asked for a call-back or a new date: the logged outcome carries their words, so one gets booked.
        assertThat(CallerSignals.upgrade(logged, " Fine. Not now, call me again tomorrow.")).satisfies(c -> {
            assertThat(c.name()).isEqualTo("log_call_outcome");
            assertThat(c.id()).isEqualTo("c5");
            assertThat(c.arguments()).containsEntry("outcome_code", "NOT_INTERESTED")
                    .containsEntry(CallerSignals.CALLBACK_ASKED, "not now, call me again tomorrow.");
        });
        assertThat(CallerSignals.upgrade(logged, " I will pay tomorrow.")).isSameAs(logged);
        LlmClient.ToolCall loggedCallback = new LlmClient.ToolCall("c6", "log_call_outcome", Map.of("outcome_code", "CALLBACK_REQUESTED"));
        assertThat(CallerSignals.upgrade(loggedCallback, " Call me back later.")).isSameAs(loggedCallback);
        assertThat(CallerSignals.upgrade(callback, " Call me back later.")).isSameAs(callback);
    }

    @Test
    void aCallBackTakenBackIsHeardInTheCallersWords() {
        Map<String, String> withdrawn = new LinkedHashMap<>();
        withdrawn.put("No need to call me back.", "no need to call me back.");
        withdrawn.put("Okay. Actually, you don't have to call me back, I will pay online.",
                "actually, you don't have to call me back, i will pay online.");
        withdrawn.put("Call me back at 4. Sorry, no need for a callback, I paid already.",
                "sorry, no need for a callback, i paid already.");
        withdrawn.put("Please cancel the call back.", "please cancel the call back.");
        withdrawn.put("I don't need anyone to call me back.", "i don't need anyone to call me back.");
        withdrawn.put("Don't bother calling me back.", "don't bother calling me back.");
        withdrawn.forEach((said, sentence) -> assertThat(CallerSignals.callbackWithdrawn(said)).as(said).isEqualTo(sentence));
        // Asked again afterwards, only a limit, a condition or a question, or never said: not taken back.
        for (String said : List.of("No need to call me back today. Call me tomorrow at 11.", "Don't call me back after 6 pm.",
                "No need to call me back, just call me tomorrow.", "If you don't call me back I will complain.",
                "Why don't you call me back later?", "Don't call me back. Actually, call me back tomorrow.",
                "I don't want to change the date.", "Please call me back at 4.")) {
            assertThat(CallerSignals.callbackWithdrawn(said)).as(said).isNull();
        }
        assertThat(CallerSignals.callbackWithdrawn(null)).isNull();
        // A call-back taken back is no longer one asked for, so logging the outcome does not book it.
        assertThat(CallerSignals.callbackAsked("Call me back at 4. Actually, no need to call me back.")).isNull();
        assertThat(CallerSignals.callbackAsked("No need to call me back today. Call me tomorrow at 11.")).isEqualTo("call me tomorrow at 11.");
        LlmClient.ToolCall logged = new LlmClient.ToolCall("c7", "log_call_outcome", Map.of("outcome_code", "WILL_ACT"));
        assertThat(CallerSignals.upgrade(logged, " Call me back at 4. Actually, no need to call me back.")).isSameAs(logged);
    }

    @Test
    void aCallBackAskedForIsHeardInTheCallersWords() {
        Map<String, String> asked = new LinkedHashMap<>();
        asked.put("I'm busy, call me back later.", "i'm busy, call me back later.");
        asked.put("Can we change it to next Tuesday instead?", "can we change it to next tuesday instead?");
        asked.put("Call me in an hour.", "call me in an hour.");
        asked.put("I'm not free now. Call me tomorrow.", "call me tomorrow.");
        // The negative is checked sentence by sentence and only for the call-back itself.
        asked.put("Don't call me now, call me back later.", "don't call me now, call me back later.");
        asked.put("Don't call me back. Actually, call me back tomorrow.", "actually, call me back tomorrow.");
        asked.forEach((said, sentence) -> assertThat(CallerSignals.callbackAsked(said)).as(said).isEqualTo(sentence));
        for (String said : List.of("I don't need a callback.", "I don't need a call-back, thank you.", "No need to call me back.",
                "Please don't reschedule it.", "I don't want to change the date.", "Why did you call me?", "I will pay tomorrow.")) {
            assertThat(CallerSignals.callbackAsked(said)).as(said).isNull();
        }
        assertThat(CallerSignals.callbackAsked(null)).isNull();
    }

    @Test
    void aCallBackTheModelForgotIsBookedAnyway() throws Exception {
        String admin = admin();
        long contact = contact(admin);
        String callId = JsonPath.read(mvc.perform(auth(post("/api/voice/test-calls"), admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"contactId\":" + contact + ",\"scriptName\":\"Enquiry follow-up\",\"brain\":\"LOCAL\"}"))
                .andReturn().getResponse().getContentAsString(), "$.callId");
        int before = REQUESTS.size();
        // The stand-in model only records ACKNOWLEDGED; the caller asked to be called at 4.
        mvc.perform(auth(post("/api/voice/test-calls/" + callId + "/say"), admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"Okay, noted. Can you call me back at 4 PM?\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.added[?(@.tool == 'log_call_outcome')].status").value(Matchers.contains("OK")))
                .andExpect(jsonPath("$.outcome").value("ACKNOWLEDGED"));
        // The model is told the call-back was booked, so it can say so.
        List<Map<String, Object>> sent = cast(REQUESTS.get(REQUESTS.size() - 1).get("messages"));
        assertThat(REQUESTS.size()).isGreaterThan(before);
        assertThat(String.valueOf(sent.get(sent.size() - 1).get("content"))).contains("callback_id").contains("call you back");
        // Invented reasons models use are understood; a wrong person is not a hand-over.
        assertThat(CallerSignals.reason("DISPUTE")).isEqualTo(Voice.HandoffReason.COMPLAINT_OR_DISPUTE);
        assertThat(CallerSignals.reason("human")).isEqualTo(Voice.HandoffReason.CALLER_REQUEST);
        assertThat(CallerSignals.reason("caller request")).isEqualTo(Voice.HandoffReason.CALLER_REQUEST);
        assertThat(CallerSignals.reason("WRONG_PERSON")).isNull();
    }

    @Test
    void aMadeUpRollNumberSpendsNoTry() throws Exception {
        String admin = admin();
        String callId = rollCall(admin);
        // The model sends "123456" though the caller said no number: not checked, and the model is told to ask.
        mvc.perform(auth(post("/api/voice/test-calls/" + callId + "/say"), admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"Yes, Deepa Iyer here.\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.added[?(@.tool == 'verify_identity')].status").value(Matchers.contains("INVALID_ARGUMENT")))
                .andExpect(jsonPath("$.added[-1].text").value("Could I have your roll number, please?"));
        // Once the caller says it, the check runs with all three tries left.
        mvc.perform(auth(post("/api/voice/test-calls/" + callId + "/say"), admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"My roll number is 464481.\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.added[?(@.tool == 'verify_identity')].status").value(Matchers.contains("OK")));
        List<Map<String, Object>> sent = cast(REQUESTS.get(REQUESTS.size() - 1).get("messages"));
        assertThat(String.valueOf(sent.get(sent.size() - 1).get("content"))).contains("\"verified\":true")
                .contains("\"attempts_left\":" + VoiceTools.MAX_VERIFY_ATTEMPTS);

        // Sent back twice at most: the third time it is checked as before, so a number heard oddly still gets through.
        String again = rollCall(admin);
        for (int i = 0; i < LlmBrain.MAX_UNHEARD_ASKS; i++) {
            mvc.perform(auth(post("/api/voice/test-calls/" + again + "/say"), admin).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"text\":\"Deepa Iyer here.\"}"))
                    .andExpect(jsonPath("$.added[?(@.tool == 'verify_identity')].status").value(Matchers.contains("INVALID_ARGUMENT")));
        }
        mvc.perform(auth(post("/api/voice/test-calls/" + again + "/say"), admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"Deepa Iyer here.\"}"))
                .andExpect(jsonPath("$.added[?(@.tool == 'verify_identity')].status").value(Matchers.contains("OK")));
        sent = cast(REQUESTS.get(REQUESTS.size() - 1).get("messages"));
        assertThat(String.valueOf(sent.get(sent.size() - 1).get("content"))).contains("\"verified\":false")
                .contains("\"attempts_left\":" + (VoiceTools.MAX_VERIFY_ATTEMPTS - 1));
    }

    @Test
    void anIdentityNumberMustHaveBeenSaid() {
        assertThat(FactGuard.numberSaid("123456", " (The call has connected.) Yes, this is Joseph.", false)).isFalse();
        assertThat(FactGuard.numberSaid("NR-464481", " My roll number is 464481.", false)).isTrue();
        assertThat(FactGuard.numberSaid("464481", " It's 4 6 4 4 8 1.", false)).isTrue();
        assertThat(FactGuard.numberSaid("464481", " Four six, double four, eight one.", false)).isTrue();
        assertThat(FactGuard.numberSaid("464481", " It's NR464481.", false)).isTrue();
        assertThat(FactGuard.numberSaid("4545", " Forty-five forty-five.", false)).isTrue();
        assertThat(FactGuard.numberSaid("1203", " Twelve oh three.", false)).isTrue();
        assertThat(FactGuard.numberSaid("464481", " It's 464482.", false)).isFalse();
        // Too short to judge, and a number said like "two thousand five" is not judged.
        assertThat(FactGuard.numberSaid("12", " Hello.", false)).isTrue();
        assertThat(FactGuard.numberSaid("2005", " Two thousand five.", true)).isTrue();
        // A date: only its year is judged, wherever the model put it.
        assertThat(FactGuard.numberSaid("2005-03-12", " The 12th of March, 2005.", true)).isTrue();
        assertThat(FactGuard.numberSaid("12032005", " 12 March 2005.", true)).isTrue();
        assertThat(FactGuard.numberSaid("1990-01-01", " The 12th of March, 2005.", true)).isFalse();
        assertThat(FactGuard.spokenDigits("Triple seven, ninety, 12")).isEqualTo("7779012");
    }

    @Test
    void factsNobodyGaveAreCaught() {
        String heard = "Short sentences (under 20 words). Your EMI amount is 5,000 rupees, due Friday 3 October 2026.";
        assertThat(FactGuard.unheard("Your visit is on Thursday, 20th April.", heard)).containsExactly("thursday", "april");
        assertThat(FactGuard.unheard("Your EMI of 5,000 rupees is due on Friday 3 October 2026.", heard)).isEmpty();
        // The same list as the training kit's checker gives (sim.unheard): a number and a length of time.
        assertThat(FactGuard.unheard("You owe 7,500 rupees within 2 days.", heard)).containsExactly("7", "500", "2", "2 days");
        // "may" as an ordinary word is not a month.
        assertThat(FactGuard.unheard("May I have your full name?", heard)).isEmpty();
        assertThat(FactGuard.unheard("It is due on 12 May.", heard)).containsExactly("12", "may");
    }

    @Test
    void promisesOfAResultAreCaught() {
        // A guarantee of anything, an "assured" result, or certainty about getting a seat, admission, approval or cure.
        assertThat(FactGuard.promises("We guarantee admission.")).containsExactly("guarantee");
        assertThat(FactGuard.promises("Your admission is guaranteed.")).containsExactly("guaranteed");
        assertThat(FactGuard.promises("This is an assured seat.")).containsExactly("assured seat");
        assertThat(FactGuard.promises("Don't worry, you will definitely get a seat in a government college."))
                .containsExactly("definitely get a seat");
        assertThat(FactGuard.promises("You are 100% going to get admission.")).containsExactly("100% going to get admission");
        assertThat(FactGuard.promises("I promise you will be allotted a seat.")).containsExactly("promise you will be allotted a seat");
        assertThat(FactGuard.promises("You'll get a seat for sure.")).containsExactly("get a seat for sure");
        assertThat(FactGuard.promises("I can't promise anything, but you will surely get into a good college."))
                .containsExactly("surely get into a good college");
        assertThat(FactGuard.promises("Your loan will definitely get approved.")).containsExactly("definitely get approved");
        // An honest answer is not a promise: the pack's own answer, and other ways of saying no.
        assertThat(FactGuard.promises("No one can guarantee a seat. Admission depends on your rank, category, the choices"
                + " you fill and the seats available.")).isEmpty();
        assertThat(FactGuard.promises("There is no guarantee of a seat.")).isEmpty();
        assertThat(FactGuard.promises("Unfortunately, a seat is not guaranteed.")).isEmpty();
        assertThat(FactGuard.promises("I can’t guarantee a seat.")).isEmpty();
        assertThat(FactGuard.promises("I cannot say for sure that you will get a seat.")).isEmpty();
        assertThat(FactGuard.promises("Nobody can promise you will get a seat.")).isEmpty();
        // Ordinary help is not a promise either.
        assertThat(FactGuard.promises("Certainly, I can ask a counsellor to call you about your college choices.")).isEmpty();
        assertThat(FactGuard.promises("Definitely, I can help you with the admission process.")).isEmpty();
        assertThat(FactGuard.promises("I can certainly help you get your documents ready for admission.")).isEmpty();
        assertThat(FactGuard.promises("Rest assured, a counsellor will call you about your seat.")).isEmpty();
        assertThat(FactGuard.promises("Please make sure to finish reporting to secure your seat.")).isEmpty();
        assertThat(FactGuard.promises("You will definitely get a call back from our team.")).isEmpty();
        assertThat(FactGuard.promises(null)).isEmpty();
    }

    @Test
    void aPromisedSeatIsNeverSpoken() throws Exception {
        String admin = admin();
        long contact = contact(admin);
        String callId = JsonPath.read(mvc.perform(auth(post("/api/voice/test-calls"), admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"contactId\":" + contact + ",\"scriptName\":\"Enquiry follow-up\",\"brain\":\"LOCAL\"}"))
                .andReturn().getResponse().getContentAsString(), "$.callId");
        // The note makes the model behave: the caller hears only the second, honest answer.
        assertThat(say(admin, callId, "Will I get a seat?"))
                .isEqualTo("I'm sorry, no one can promise a seat. A counsellor can talk it through with you.");
        // This model keeps promising after the note: a person takes over, and the promise is never heard.
        mvc.perform(auth(post("/api/voice/test-calls/" + callId + "/say"), admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"Promise me I will get a seat.\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.added[*].tool").value(Matchers.hasItem("request_human_handoff")))
                .andExpect(jsonPath("$.added[?(@.role == 'agent')].text").value(Matchers.everyItem(
                        Matchers.not(Matchers.containsStringIgnoringCase("definitely")))))
                .andExpect(jsonPath("$.over").value(true));
    }

    @Test
    void anInventedHandOverReasonIsAskedAgain() throws Exception {
        String admin = admin();
        long contact = contact(admin);
        String callId = JsonPath.read(mvc.perform(auth(post("/api/voice/test-calls"), admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"contactId\":" + contact + ",\"scriptName\":\"Enquiry follow-up\",\"brain\":\"LOCAL\"}"))
                .andReturn().getResponse().getContentAsString(), "$.callId");
        mvc.perform(auth(post("/api/voice/test-calls/" + callId + "/say"), admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"Please connect me to a person.\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.added[?(@.tool == 'request_human_handoff')].status").value(Matchers.contains("INVALID_ARGUMENT", "OK")))
                .andExpect(jsonPath("$.over").value(true));
    }

    @Test
    void whenTheModelFailsAPersonTakesOver() throws Exception {
        String admin = admin();
        long contact = contact(admin);
        String callId = JsonPath.read(mvc.perform(auth(post("/api/voice/test-calls"), admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"contactId\":" + contact + ",\"scriptName\":\"Enquiry follow-up\",\"brain\":\"LOCAL\"}"))
                .andReturn().getResponse().getContentAsString(), "$.callId");
        mvc.perform(auth(post("/api/voice/test-calls/" + callId + "/say"), admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"please break now\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.over").value(true))
                .andExpect(jsonPath("$.added[*].tool").value(Matchers.hasItems("ai_model", "request_human_handoff")));
    }

    @Test
    void claudeIsRefusedWithoutAKey() throws Exception {
        String admin = admin();
        mvc.perform(auth(post("/api/voice/test-calls"), admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"scriptName\":\"Incoming calls\",\"brain\":\"CLAUDE\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value(Matchers.containsString("Anthropic API key")));
    }

    @Test
    void aToolCallWrittenAsTextIsMadeNotSpoken() {
        List<LlmClient.ToolSpec> tools = List.of(
                new LlmClient.ToolSpec("log_call_outcome", "Records how the call ended.", Map.of("type", "object")),
                new LlmClient.ToolSpec("opt_out", "Stops the calls.", Map.of("type", "object")));
        // As small models write it, underscores and all lost.
        LlmClient.Reply r = LlmClients.recoverWrittenCalls(
                "Thank you. logcalloutcome({\"outcome_code\": \"CALLBACK_REQUESTED\", \"note\": \"5 PM\"})", tools, JSON);
        assertThat(r.toolCalls()).singleElement().satisfies(c -> {
            assertThat(c.name()).isEqualTo("log_call_outcome");
            assertThat(c.arguments()).containsEntry("outcome_code", "CALLBACK_REQUESTED");
        });
        assertThat(r.text()).isEqualTo("Thank you.");
        // Qwen's own tool-call format, left in the text.
        r = LlmClients.recoverWrittenCalls("<tool_call>\n{\"name\": \"opt_out\", \"arguments\": {\"scope\": \"AI_CALLS\"}}\n</tool_call>", tools, JSON);
        assertThat(r.toolCalls()).singleElement().satisfies(c -> assertThat(c.name()).isEqualTo("opt_out"));
        assertThat(r.text()).isEmpty();
        // Ordinary speech, or a call to a tool that does not exist, is left alone.
        assertThat(LlmClients.recoverWrittenCalls("We are open from 9 to 6.", tools, JSON).toolCalls()).isEmpty();
        assertThat(LlmClients.recoverWrittenCalls("delete_everything({\"all\": true})", tools, JSON).toolCalls()).isEmpty();
    }

    @Test
    void longRepliesAreCutToThreeSentences() {
        assertThat(LlmBrain.brief("One. Two. Three.")).isEqualTo("One. Two. Three.");
        assertThat(LlmBrain.brief("One. Two! Three. Four. When can you pay?")).isEqualTo("One. Two! When can you pay?");
        // "Dr." does not end a sentence.
        assertThat(LlmBrain.brief("Your doctor is Dr. Meera Rao. It is at 4 pm. Bring your card.")).isEqualTo(
                "Your doctor is Dr. Meera Rao. It is at 4 pm. Bring your card.");
    }

    @Test
    void spokenTextLosesMarkdown() {
        assertThat(LlmBrain.spoken("**Sure!**\n- Monday to Friday\n- 9 to 6")).isEqualTo("Sure! Monday to Friday 9 to 6");
        assertThat(LlmBrain.spoken(null)).isEmpty();
        // Hidden reasoning is never read aloud, finished or cut off.
        assertThat(LlmBrain.spoken("<think>\nThe caller is busy.\n</think>\n\nNo problem. When should we call?"))
                .isEqualTo("No problem. When should we call?");
        assertThat(LlmBrain.spoken("Sure. <think>maybe I should")).isEqualTo("Sure.");
    }

    // ------------------------------------------------------------------ the stand-in model server

    private static HttpServer startModel() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/v1/models", ex -> reply(ex, 200, "{\"data\":[{\"id\":\"test-model\"}]}"));
            server.createContext("/v1/chat/completions", AiBrainIntegrationTest::chat);
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** First turn: ask for the FAQ tool. After the tool answers: reply (with markdown, to be cleaned). */
    private static void chat(HttpExchange ex) throws IOException {
        Map<String, Object> body = JSON.readValue(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8), Map.class);
        REQUESTS.add(body);
        List<Map<String, Object>> messages = cast(body.get("messages"));
        Map<String, Object> lastMsg = messages.get(messages.size() - 1);
        if (String.valueOf(lastMsg.get("content")).contains("break")) {
            reply(ex, 500, "{\"error\":\"model crashed\"}");
            return;
        }
        if (String.valueOf(lastMsg.get("content")).contains("say goodbye")) {
            reply(ex, 200, "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"Thanks for your time. "
                    + "Dr. Rao will be glad to hear it. We will be in touch. Have a lovely day. Goodbye.\"}}]}");
            return;
        }
        String lastCaller = messages.stream().filter(m -> "user".equals(m.get("role"))).reduce((a, b) -> b)
                .map(m -> String.valueOf(m.get("content"))).orElse("");
        if (lastCaller.contains("lost my job")) {
            // Books an ordinary call-back for a distressed caller; the CRM should make it the urgent hand-over.
            answer(ex, "tool".equals(lastMsg.get("role")) ? "I'm so sorry. Someone from our team will call you. Take care, goodbye."
                    : "<tool_call>\n{\"name\": \"schedule_callback\", \"arguments\": {\"preferred_time_text\": \"later\", "
                    + "\"reason\": \"Wants a call later.\"}}\n</tool_call>");
            return;
        }
        if (lastCaller.contains("Why are you calling Harish")) {
            answer(ex, String.valueOf(messages.get(0).get("content")).contains("PRIVATE NOTE")
                    ? "It is about their account with us. May I have your full name?"
                    : "I'm calling about an overdue EMI payment.");
            return;
        }
        if (lastCaller.contains("Why are you calling Meena")) {
            answer(ex, String.valueOf(messages.get(0).get("content")).contains("PRIVATE NOTE")
                    ? "It is about their account with us. May I have your full name?"
                    : "It is about your policy renewal.");
            return;
        }
        if (lastCaller.contains("This is Kavya")) {
            answer(ex, "I'm calling to remind you that your check-up is due.");
            return;
        }
        if (lastCaller.contains("This is Sunil") || lastCaller.contains("real person")) {
            answer(ex, "I'm calling about an overdue EMI payment.");
            return;
        }
        if (lastCaller.contains("stop calling")) {
            // Records only that the caller is not interested; the CRM should run the opt-out.
            answer(ex, "tool".equals(lastMsg.get("role")) ? "Understood. Goodbye."
                    : "<tool_call>\n{\"name\": \"log_call_outcome\", \"arguments\": {\"outcome_code\": \"NOT_INTERESTED\"}}\n</tool_call>");
            return;
        }
        if (lastCaller.contains("call me back at 4 PM")) {
            // Records ACKNOWLEDGED and forgets the call-back; the CRM should book it.
            answer(ex, "tool".equals(lastMsg.get("role")) ? "Thank you, goodbye."
                    : "<tool_call>\n{\"name\": \"log_call_outcome\", \"arguments\": {\"outcome_code\": \"ACKNOWLEDGED\"}}\n</tool_call>");
            return;
        }
        if (lastCaller.contains("Deepa Iyer here")) {
            // Makes up a roll number the caller never said (NEET test calls, 7 Dec); asks for it once the CRM refuses it.
            String last = String.valueOf(lastMsg.get("content"));
            answer(ex, !"tool".equals(lastMsg.get("role")) ? verify("123456")
                    : last.contains("has not said") ? "Could I have your roll number, please?" : "Thank you.");
            return;
        }
        if (lastCaller.contains("roll number is 464481")) {
            answer(ex, !"tool".equals(lastMsg.get("role")) ? verify("464481") : "Thank you, that's verified.");
            return;
        }
        if (lastCaller.contains("Hello? Hello?")) {
            answer(ex, "Sorry, could you say that again?");
            return;
        }
        if (lastCaller.contains("when is my visit")) {
            // Invents a date, unless the CRM's private note (FactGuard) told it not to guess.
            answer(ex, String.valueOf(messages.get(0).get("content")).contains("PRIVATE NOTE")
                    ? "I'm sorry, I can't check that right now. Shall I ask our team to call you?"
                    : "Your visit is on Thursday, 20th April.");
            return;
        }
        if (lastCaller.contains("Will I get a seat")) {
            // Promises a seat, unless the CRM's private note (FactGuard.promises) told it not to.
            answer(ex, String.valueOf(messages.get(0).get("content")).contains("PRIVATE NOTE")
                    ? "I'm sorry, no one can promise a seat. A counsellor can talk it through with you."
                    : "Don't worry, you will definitely get a seat.");
            return;
        }
        if (lastCaller.contains("Promise me")) {
            answer(ex, "Yes, you will definitely get a seat in a good college.");
            return;
        }
        if (lastCaller.contains("connect me")) {
            // Invents a hand-over reason first; uses a valid one once the CRM refuses it.
            String last = String.valueOf(lastMsg.get("content"));
            // "WRONG_PERSON" is never a hand-over reason ("DISPUTE" would now be understood: CallerSignals).
            answer(ex, !"tool".equals(lastMsg.get("role")) ? handoff("WRONG_PERSON")
                    : last.contains("INVALID_ARGUMENT") ? handoff("CALLER_REQUEST") : "Of course. Please stay on the line.");
            return;
        }
        if (lastCaller.contains("call me later")) {
            // Books the call-back, then forgets log_call_outcome and says goodbye.
            String content = "tool".equals(lastMsg.get("role")) ? "Of course. Our team will call you back. Thank you, goodbye."
                    : "<tool_call>\n{\"name\": \"schedule_callback\", \"arguments\": {\"preferred_time_text\": \"later\", "
                    + "\"reason\": \"Busy; asked for a call later.\"}}\n</tool_call>";
            reply(ex, 200, JSON.writeValueAsString(Map.of("choices", List.of(Map.of("message", Map.of("role", "assistant",
                    "content", content))))));
            return;
        }
        if ("tool".equals(lastMsg.get("role"))) {
            reply(ex, 200, "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"**Let me help:** our team can call you back.\"}}]}");
            return;
        }
        // As Ollama returns it when no tools are passed: the model's own <tool_call> text.
        reply(ex, 200, JSON.writeValueAsString(Map.of("choices", List.of(Map.of("message", Map.of("role", "assistant",
                "content", "<tool_call>\n{\"name\": \"search_faq\", \"arguments\": {\"query\": \"opening hours\"}}\n</tool_call>"))))));
    }

    private static String verify(String roll) {
        return "<tool_call>\n{\"name\": \"verify_identity\", \"arguments\": {\"full_name\": \"Deepa Iyer\", "
                + "\"answers\": {\"brain_roll\": \"" + roll + "\"}}}\n</tool_call>";
    }

    private static String handoff(String reason) {
        return "<tool_call>\n{\"name\": \"request_human_handoff\", \"arguments\": {\"reason_code\": \"" + reason
                + "\", \"summary\": \"Asked for a person.\"}}\n</tool_call>";
    }

    private static void answer(HttpExchange ex, String content) throws IOException {
        reply(ex, 200, JSON.writeValueAsString(Map.of("choices", List.of(Map.of("message", Map.of("role", "assistant",
                "content", content))))));
    }

    private static void reply(HttpExchange ex, int status, String json) throws IOException {
        byte[] b = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("content-type", "application/json");
        ex.sendResponseHeaders(status, b.length);
        ex.getResponseBody().write(b);
        ex.close();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> cast(Object o) {
        return (List<Map<String, Object>>) o;
    }

    // ------------------------------------------------------------------ helpers

    /** A test call to a contact with a private detail, so this call needs the identity check. */
    private String reminderCall(String token) throws Exception {
        if (!privateField) {
            mvc.perform(auth(post("/api/fields"), token).contentType(MediaType.APPLICATION_JSON).content(
                            "{\"label\":\"Brain Private\",\"fieldType\":\"TEXT\",\"agentAccess\":\"AFTER_VERIFY\","
                                    + "\"verifyWith\":false,\"sortOrder\":10,\"active\":true}"))
                    .andExpect(status().isCreated());
            privateField = true;
        }
        String phone = "9" + String.format("%09d", SEQ.incrementAndGet());
        MvcResult r = mvc.perform(auth(post("/api/contacts"), token).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fullName\":\"Harish Kumar\",\"phone\":\"" + phone + "\",\"fields\":{\"brain_private\":\"1234\"}}"))
                .andExpect(status().isCreated()).andReturn();
        long contact = ((Number) JsonPath.read(r.getResponse().getContentAsString(), "$.id")).longValue();
        return JsonPath.read(mvc.perform(auth(post("/api/voice/test-calls"), token).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"contactId\":" + contact + ",\"scriptName\":\"Payment reminder\",\"brain\":\"LOCAL\"}"))
                .andExpect(jsonPath("$.callId").exists()).andReturn().getResponse().getContentAsString(), "$.callId");
    }

    /** A test call to Deepa Iyer, whose roll number 464481 is on file for the identity check. */
    private String rollCall(String token) throws Exception {
        if (!rollField) {
            mvc.perform(auth(post("/api/fields"), token).contentType(MediaType.APPLICATION_JSON).content(
                            "{\"label\":\"Brain Roll\",\"fieldType\":\"TEXT\",\"agentAccess\":\"NONE\","
                                    + "\"verifyWith\":true,\"sortOrder\":11,\"active\":true}"))
                    .andExpect(status().isCreated());
            rollField = true;
        }
        String phone = "9" + String.format("%09d", SEQ.incrementAndGet());
        MvcResult r = mvc.perform(auth(post("/api/contacts"), token).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fullName\":\"Deepa Iyer\",\"phone\":\"" + phone + "\",\"fields\":{\"brain_roll\":\"464481\"}}"))
                .andExpect(status().isCreated()).andReturn();
        long contact = ((Number) JsonPath.read(r.getResponse().getContentAsString(), "$.id")).longValue();
        return JsonPath.read(mvc.perform(auth(post("/api/voice/test-calls"), token).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"contactId\":" + contact + ",\"scriptName\":\"Payment reminder\",\"brain\":\"LOCAL\"}"))
                .andExpect(jsonPath("$.callId").exists()).andReturn().getResponse().getContentAsString(), "$.callId");
    }

    /** Everything the caller hears in reply. */
    private String say(String token, String callId, String text) throws Exception {
        List<String> said = JsonPath.read(mvc.perform(auth(post("/api/voice/test-calls/" + callId + "/say"), token)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"" + text + "\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.added[?(@.role == 'agent')].text");
        return String.join(" ", said);
    }

    private long contact(String token) throws Exception {
        String phone = "9" + String.format("%09d", SEQ.incrementAndGet());
        MvcResult r = mvc.perform(auth(post("/api/contacts"), token).contentType(MediaType.APPLICATION_JSON)
                .content("{\"fullName\":\"Brain Test\",\"phone\":\"" + phone + "\"}")).andExpect(status().isCreated()).andReturn();
        return ((Number) JsonPath.read(r.getResponse().getContentAsString(), "$.id")).longValue();
    }

    private String admin() throws Exception {
        return JsonPath.read(mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"admin@test.local\",\"password\":\"AdminPass123!\"}"))
                .andReturn().getResponse().getContentAsString(), "$.accessToken");
    }

    private static MockHttpServletRequestBuilder auth(MockHttpServletRequestBuilder b, String token) {
        return b.header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
    }
}
