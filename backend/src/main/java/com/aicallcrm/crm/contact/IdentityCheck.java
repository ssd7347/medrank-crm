package com.aicallcrm.crm.contact;

import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import com.aicallcrm.crm.contact.FieldDefinition.AgentAccess;

/**
 * Who the AI agent can check only by their full name. A person with a detail kept for after the check (an amount due,
 * an appointment time) must prove who they are, but the agent asks only the "Ask to confirm" questions that have an answer on file
 * (VoiceTools): with none filled in, the right full name is enough. The import and the contact page both warn.
 */
final class IdentityCheck {

    private IdentityCheck() {
    }

    /** The "Ask to confirm" fields in use, in field order. */
    static List<FieldDefinition> confirmWith(Collection<FieldDefinition> defs) {
        return defs.stream().filter(f -> f.isActive() && f.isVerifyWith())
                .sorted(Comparator.comparingInt(FieldDefinition::getSortOrder)).toList();
    }

    /** The fields the agent may tell only a caller who passed the check. */
    static List<FieldDefinition> afterCheck(Collection<FieldDefinition> defs) {
        return defs.stream().filter(f -> f.isActive() && f.getAgentAccess() == AgentAccess.AFTER_VERIFY).toList();
    }

    /** Whether someone with these values has a detail kept for after the check but no answer to check them with. */
    static boolean nameOnly(Map<String, String> values, List<FieldDefinition> confirmWith,
                            List<FieldDefinition> afterCheck) {
        return !confirmWith.isEmpty() && afterCheck.stream().anyMatch(f -> filled(values, f))
                && confirmWith.stream().noneMatch(f -> filled(values, f));
    }

    /** "They have no Roll number, so the AI agent ..." for one person; null when the check has an answer to use. */
    static String warning(Map<String, String> values, Collection<FieldDefinition> defs) {
        List<FieldDefinition> confirm = confirmWith(defs);
        if (!nameOnly(values, confirm, afterCheck(defs))) {
            return null;
        }
        return "No " + String.join(" or ", confirm.stream().map(FieldDefinition::getLabel).toList())
                + " is filled in, so the AI agent can check who this person is only by their full name before it "
                + "shares their details. Fill one in before they are called.";
    }

    private static boolean filled(Map<String, String> values, FieldDefinition f) {
        String v = values.get(f.getFieldKey());
        return v != null && !v.isBlank();
    }
}
