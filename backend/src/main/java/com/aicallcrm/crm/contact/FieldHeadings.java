package com.aicallcrm.crm.contact;

import java.util.Map;

/**
 * Other names a lead list may give a custom field (the starter packs list them): a list with "NEET Roll No." fills the
 * pack's "Roll number" field, the one the identity check uses, instead of making a field of its own.
 */
public interface FieldHeadings {

    /**
     * Heading key ({@link FieldService#keyOf}) to field key: "neet_roll_no" to "roll_number". The import uses an entry
     * only when that field exists.
     */
    Map<String, String> headings();
}
