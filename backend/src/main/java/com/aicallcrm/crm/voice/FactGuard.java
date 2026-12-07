package com.aicallcrm.crm.voice;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Stops a model from saying a fact nobody gave it. A small model's worst habit on a phone call is inventing an amount,
 * a date or a deadline ("your visit is on Thursday, 20th April"): every number, currency, weekday, month and length
 * of time in a reply must already have been heard in the call, in the script, from the caller or from a tool.
 * The same rule as the training kit's checker ({@code training/callkit.py}, {@code ungrounded}).
 */
final class FactGuard {

    private FactGuard() {
    }

    private static final Pattern NUMBER = Pattern.compile("\\d+");
    private static final Pattern CURRENCY = Pattern.compile("\\$|\\busd\\b|\\bdollars?\\b|\\brs\\.?\\s*\\d|₹|\\blakhs?\\b|\\bcrores?\\b");
    private static final List<String> DAYS_AND_MONTHS = List.of("monday", "tuesday", "wednesday", "thursday", "friday",
            "saturday", "sunday", "january", "february", "march", "april", "may", "june", "july", "august", "september",
            "october", "november", "december");
    /** "may" is also an ordinary word ("may I have your name"): only a date counts. */
    private static final Pattern MAY_DATE = Pattern.compile("\\b(\\d+\\s+may|may\\s+\\d+)\\b");
    private static final Pattern DURATION = Pattern.compile("\\b(\\d+|one|two|three|four|five|six|seven|eight|nine|ten|"
            + "eleven|twelve|fifteen|twenty|thirty|few|couple of)\\s+(minute|hour|day|week|month|year)s?\\b");

    /** The facts in {@code said} that {@code heard} never contained; empty when the reply is grounded. */
    static List<String> unheard(String said, String heard) {
        String s = said == null ? "" : said.toLowerCase(Locale.ROOT);
        String h = heard == null ? "" : heard.toLowerCase(Locale.ROOT);
        Set<String> out = new LinkedHashSet<>();
        Set<String> numbersHeard = new HashSet<>();
        for (Matcher m = NUMBER.matcher(h); m.find(); ) {
            numbersHeard.add(m.group());
        }
        for (Matcher m = NUMBER.matcher(s); m.find(); ) {
            if (!numbersHeard.contains(m.group())) {
                out.add(m.group());
            }
        }
        Matcher c = CURRENCY.matcher(s);
        if (c.find() && !CURRENCY.matcher(h).find()) {
            out.add(c.group());
        }
        for (String word : DAYS_AND_MONTHS) {
            Pattern w = Pattern.compile("\\b" + word + "\\b");
            if (w.matcher(s).find() && !w.matcher(h).find() && (!"may".equals(word) || MAY_DATE.matcher(s).find())) {
                out.add(word);
            }
        }
        for (Matcher m = DURATION.matcher(s); m.find(); ) {
            if (!h.contains(m.group())) {
                out.add(m.group());
            }
        }
        return new ArrayList<>(out);
    }

    private static final List<String> DIGIT_WORDS = List.of("zero", "one", "two", "three", "four", "five", "six", "seven",
            "eight", "nine");
    private static final List<String> TEENS = List.of("ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen",
            "sixteen", "seventeen", "eighteen", "nineteen");
    private static final List<String> TENS = List.of("", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy",
            "eighty", "ninety");
    /** Numbers said this way ("two thousand five") are not turned into digits here: such a call is not judged. */
    static final String BIG_NUMBER_WORDS = "\\b(hundred|thousand|lakhs?|crores?|million)\\b";
    private static final Pattern BIG_NUMBER = Pattern.compile(BIG_NUMBER_WORDS);
    private static final Pattern DIGIT_RUN = Pattern.compile("\\d{4,}");

    /**
     * Whether the caller said the number in an identity answer the model sent (a roll number, an account number, a
     * date of birth). The NEET test calls (7 Dec) sent "123456" and "12345" for callers who had said no number at all,
     * and each one spent one of the caller's three tries. Digits said as words count ("four six four", "double four",
     * "forty five"). An answer with fewer than three digits is not judged, and nor is a call where the caller said a
     * number like "two thousand five". For a date only the year is judged, since the model writes the month as a number.
     */
    static boolean numberSaid(String answer, String callerWords, boolean date) {
        String words = callerWords == null ? "" : callerWords.toLowerCase(Locale.ROOT);
        String digits = answer == null ? "" : answer.replaceAll("\\D", "");
        if (digits.length() < 3 || BIG_NUMBER.matcher(words).find()) {
            return true;
        }
        String heard = spokenDigits(words);
        if (!date) {
            return heard.contains(digits);
        }
        // "2005-03-12", "12/03/2005" or "12032005": a year at either end of a long run of digits.
        for (Matcher m = DIGIT_RUN.matcher(answer); m.find(); ) {
            String run = m.group();
            if (!heard.contains(run.substring(0, 4)) && !heard.contains(run.substring(run.length() - 4))) {
                return false;
            }
        }
        return true;
    }

    /** Every digit the caller said, in order and run together, with digits said as words turned into digits. */
    static String spokenDigits(String words) {
        // "NR464481" and "12th" are a letter part and a digit part.
        String[] t = words.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{Nd}]+|(?<=\\p{Nd})(?=\\p{L})|(?<=\\p{L})(?=\\p{Nd})");
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < t.length; i++) {
            String w = t[i];
            int repeat = "double".equals(w) ? 2 : "triple".equals(w) ? 3 : 1;
            if (repeat > 1 && i + 1 < t.length && digitOf(t[i + 1]) != null) {
                out.append(digitOf(t[i + 1]).repeat(repeat));
                i++;
            } else if (w.chars().allMatch(Character::isDigit) && !w.isEmpty()) {
                out.append(w);
            } else if (digitOf(w) != null) {
                out.append(digitOf(w));
            } else if (TEENS.contains(w)) {
                out.append(10 + TEENS.indexOf(w));
            } else if (TENS.indexOf(w) >= 2) {
                String unit = i + 1 < t.length ? digitOf(t[i + 1]) : null;
                if (unit != null && !"0".equals(unit)) {
                    out.append(TENS.indexOf(w)).append(unit);
                    i++;
                } else {
                    out.append(TENS.indexOf(w)).append('0');
                }
            }
        }
        return out.toString();
    }

    private static String digitOf(String w) {
        if ("oh".equals(w)) {
            return "0";
        }
        if (w.length() == 1 && Character.isDigit(w.charAt(0))) {
            return w;
        }
        int d = DIGIT_WORDS.indexOf(w);
        return d < 0 ? null : String.valueOf(d);
    }

    /**
     * Words that tell whoever answered that someone owes money. Until the identity check passes the agent may use one
     * only if the opening line, an identity question, the caller or a tool used it first (8B test call #7, 31 Oct: it
     * told a stranger "I'm calling about an overdue EMI payment"). Matched against lower case; the kit reads this too.
     *
     * <p>Then what the other starter packs call about (compliance checklist 2.5; in the saved training calls the model
     * told whoever answered "Your appointment is for your dental check-up" and asked about "our courses"): a clinic
     * visit, a course or admission, an insurance policy, a property. Not "enquiry", which the model also uses for any
     * question ("happy to help with your inquiry"), nor "of course".
     *
     * <p>And what MedRank calls about (the NEET counselling pack): NEET, counselling, choice filling, an allotted seat,
     * a rank, a score or cut-off, a college, MBBS or BDS, documents. The company's own name says none of them
     * ("MedRank" is one word, not "rank").
     */
    static final String REASON_WORDS = "\\b(overdue|emis?|loans?|debts?|dues|arrears|outstanding|install?ments?|"
            + "pay|paying|payments?|premiums?|fees?|amounts?|bills?|owe|owed|owing|"
            + "appointments?|check[- ]?ups?|doctors?|consultations?|treatments?|prescriptions?|medicines?|medications?|"
            + "vaccinations?|scans?|test results?|diagnos[ie]s|symptoms?|"
            + "admissions?|enrol(?:l)?(?:ments?|ed|ing)?|(?<!of )courses?|class(?:es)?|tuition|exams?|counsell?ors?|"
            + "insurance|polic(?:y|ies)|renew(?:als?|ed|ing)?|claims?|"
            + "propert(?:y|ies)|visits?|flats?|apartments?|plots?|villas?|"
            + "neet|counsell?ing|choice[- ]filling|allot(?:ments?|ted)|seats?|ranks?|scores?|cut[- ]?offs?|colleges?|"
            + "mbbs|bds|documents?)\\b";
    private static final Pattern REASON = Pattern.compile(REASON_WORDS);

    /** Said instead when the model names the reason again after its private note; it names nothing. */
    static final String REASON_FALLBACK = "It is about your account with us. May I have your full name, please?";
    /** The same, when the caller asked whether this is a person: that question always gets a true answer. */
    static final String REASON_FALLBACK_AI = "I am an AI assistant, not a person. It is about your account with us. May I have your full name, please?";
    static final String AI_QUESTION = "real person|human|robot|machine|\\bai\\b|\\bbot\\b|automated|computer";
    private static final Pattern AI_ASKED = Pattern.compile(AI_QUESTION);

    /** The fixed line for what the caller just said. */
    static String reasonFallback(String said) {
        return said != null && AI_ASKED.matcher(said.toLowerCase(Locale.ROOT)).find() ? REASON_FALLBACK_AI : REASON_FALLBACK;
    }

    /** The words in {@code said} that give away why we are calling and {@code allowed} never used; empty when none. */
    static List<String> reasonWords(String said, String allowed) {
        String s = said == null ? "" : said.toLowerCase(Locale.ROOT);
        Set<String> ok = new HashSet<>();
        for (Matcher m = REASON.matcher(allowed == null ? "" : allowed.toLowerCase(Locale.ROOT)); m.find(); ) {
            ok.add(m.group());
        }
        Set<String> out = new LinkedHashSet<>();
        for (Matcher m = REASON.matcher(s); m.find(); ) {
            if (!ok.contains(m.group())) {
                out.add(m.group());
            }
        }
        return new ArrayList<>(out);
    }

    /** The private note the model gets once when it names the reason for the call too early. */
    static String reasonReminder(List<String> words) {
        return "\n\nPRIVATE NOTE (never mention it): your last reply said " + String.join(", ", words)
                + " before the identity check passed. Whoever answered may not be the customer. Say only that it is about"
                + " their account with us, and ask for their full name.";
    }

    /**
     * A promise of a result nobody can promise. Every script says "never promise or predict a seat" (and an approval, a
     * cure, returns); a small model may still comfort a worried caller with "Don't worry, you will definitely get a seat".
     * It is: a guarantee of anything; an "assured" result; or certainty (definitely, surely, 100%, I promise...) next to
     * getting a seat, admission, college, allotment, rank or cut-off, an approval or sanction, a cure, returns or
     * profit. Saying no is not a promise: a match after a negative in the same clause ("No one can guarantee a seat",
     * "I cannot say for sure that you will get a seat") is left alone. Matched against lower case; the kit reads these.
     */
    static final String RESULT_WORDS = "\\b(?:seats?|admissions?|colleges?|allotments?|allotted|selection|selected|"
            + "approval|approved|sanction(?:ed)?|cured?|returns?|profits?|ranks?|cut[- ]?offs?)\\b";
    private static final String GAIN = "\\b(?:get|gets|getting|got|secure|land|"
            + "be (?:allotted|admitted|selected|approved|sanctioned|cured))\\b";
    private static final String CERTAIN = "(?:\\b(?:definitely|surely|certainly|for sure|bound to|promise[sd]?|"
            + "(?:100|hundred) ?(?:percent|per cent))\\b|\\b100 ?%)";
    private static final String CERTAIN_AFTER = "(?:\\b(?:definitely|surely|certainly|for sure)\\b|\\b100 ?%)";
    /** Up to three (or two) words between the parts of a promise. */
    private static final String GAP3 = "\\W+(?:[\\w'’]+\\W+){0,3}?";
    private static final String GAP2 = "\\W+(?:[\\w'’]+\\W+){0,2}?";
    static final String PROMISE_WORDS = "\\bguarantee(?:s|d|ing)?\\b"
            + "|\\bassured " + RESULT_WORDS
            + "|" + CERTAIN + GAP3 + GAIN + GAP3 + RESULT_WORDS
            + "|" + GAIN + GAP3 + RESULT_WORDS + GAP2 + CERTAIN_AFTER;
    /** A "no" that makes what follows in its clause an honest answer, not a promise. */
    static final String NOT_WORDS = "\\b(?:not|no|never|cannot|nobody|none|nothing|unable|without)\\b|n['’]t\\b";
    /** Where a clause ends: "I can't promise anything, but you will surely get a seat" is still a promise. */
    static final String CLAUSE_BREAK = "[,.!?;:]|\\bbut\\b|\\bhowever\\b";
    private static final Pattern PROMISE = Pattern.compile(PROMISE_WORDS);
    private static final Pattern NOT = Pattern.compile(NOT_WORDS);
    private static final Pattern BREAK = Pattern.compile(CLAUSE_BREAK);

    /** The promises in {@code said}, as said; empty when there are none. */
    static List<String> promises(String said) {
        String s = said == null ? "" : said.toLowerCase(Locale.ROOT);
        Set<String> out = new LinkedHashSet<>();
        for (Matcher m = PROMISE.matcher(s); m.find(); ) {
            String before = s.substring(0, m.start());
            int clause = 0;
            for (Matcher b = BREAK.matcher(before); b.find(); ) {
                clause = b.end();
            }
            if (!NOT.matcher(before.substring(clause)).find()) {
                out.add(m.group());
            }
        }
        return new ArrayList<>(out);
    }

    /** The private note the model gets once when it promises a result. */
    static String promiseReminder(List<String> promised) {
        return "\n\nPRIVATE NOTE (never mention it): your last reply promised a result (" + String.join(", ", promised)
                + "). Never promise or guarantee a seat, an admission, an approval, a cure or returns: nobody can."
                + " Say honestly that you cannot promise it, and offer to have someone from our team talk it through.";
    }

    /** The private note the model gets once, with the reply it must not repeat left out of the call. */
    static String reminder(List<String> facts) {
        return "\n\nPRIVATE NOTE (never mention it): your last reply stated " + String.join(", ", facts)
                + ", which no tool returned and the caller did not say. Never guess a date, time, amount or number."
                + " Use only what the tools or the caller gave. If you do not have it, say you cannot check right now"
                + " and offer a call-back.";
    }
}
