package com.aicallcrm.crm.contact;

import java.util.Map;

/**
 * Other names a lead list may give a custom field (the starter packs list them): a list with "Loan Account No" fills
 * the finance pack's "Account number" field, the one the identity check uses, instead of making a field of its own.
 */
public interface FieldHeadings {

    /**
     * Heading key ({@link FieldService#keyOf}) to field key: "loan_account_no" to "account_number". The import uses an
     * entry only when that field exists.
     */
    Map<String, String> headings();
}
