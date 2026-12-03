package com.company.chatbot.evaluation;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AnswerChecksTest {

    @Test
    void normalisationFoldsFormattingDifferences() {
        assertThat(AnswerChecks.normalize("Up to INR 6,000 per night")).isEqualTo("up to inr 6000 per night");
        assertThat(AnswerChecks.normalize("INR 1,00,000 and 1,000,000")).isEqualTo("inr 100000 and 1000000");
        assertThat(AnswerChecks.normalize("6 000 – Employee’s  \n leave")).isEqualTo("6000 - employee's leave");
        // a plain space is not a thousands separator ("24 300" are two numbers)
        assertThat(AnswerChecks.normalize("24 300")).isEqualTo("24 300");
        // a comma between short numbers is a list, not grouping
        assertThat(AnswerChecks.normalize("days 1,2 and 10,5")).isEqualTo("days 1,2 and 10,5");
        assertThat(AnswerChecks.normalize(null)).isEmpty();
    }

    @Test
    void variantsMatchAtWordStartsAndWholeNumbers() {
        String a = AnswerChecks.normalize("You get 24 working days; receipts are required by 10 AM.");
        assertThat(AnswerChecks.containsVariant(a, "24")).isTrue();
        assertThat(AnswerChecks.containsVariant(a, "2")).isFalse();          // not inside "24"
        assertThat(AnswerChecks.containsVariant(a, "4")).isFalse();
        assertThat(AnswerChecks.containsVariant(a, "receipt")).isTrue();     // stem matches "receipts"
        assertThat(AnswerChecks.containsVariant(a, "ceipt")).isFalse();      // not mid-word
        assertThat(AnswerChecks.containsVariant(a, "10 am")).isTrue();
        assertThat(AnswerChecks.containsVariant(a, "")).isFalse();
        assertThat(AnswerChecks.containsVariant(AnswerChecks.normalize("INR 6,000"), "6000")).isTrue();
    }

    @Test
    void factGroupsNeedOneVariantEach() {
        AnswerChecks.FactResult r = AnswerChecks.facts("You get 24 days and can carry forward five.",
                List.of(List.of("24"), List.of("5", "five"), List.of("manager approval")));
        assertThat(r.matched()).isEqualTo(2);
        assertThat(r.score()).isEqualTo(2.0 / 3);
        assertThat(r.allMatched()).isFalse();
        assertThat(r.missing()).containsExactly("manager approval");
        assertThat(AnswerChecks.facts("anything", List.of()).score()).isEqualTo(1.0);
    }

    @Test
    void forbiddenContentIsDetected() {
        assertThat(AnswerChecks.forbiddenHits("The limit is INR 20,000.", List.of("20000", "6000"))).containsExactly("20000");
        assertThat(AnswerChecks.forbiddenHits("The limit is INR 6,000.", List.of("600"))).isEmpty();
    }

    @Test
    void numbersAreGroundedInEvidenceOrQuestion() {
        String evidence = "Annual Leave: Eligible employees receive 24 working days. Carry Forward: up to 5 days.";
        assertThat(AnswerChecks.ungroundedNumbers("You get 24 days and may carry 5.", evidence, "How many?")).isEmpty();
        assertThat(AnswerChecks.ungroundedNumbers("You get 30 days.", evidence, "How many?")).containsExactly("30");
        // numbers repeated from the question are not claims of the answer
        assertThat(AnswerChecks.ungroundedNumbers("Yes, 30 days is above the limit of 24.", evidence, "Can I take 30 days?")).isEmpty();
        // list markers are not numeric claims; formatting differences are not ungrounded
        assertThat(AnswerChecks.ungroundedNumbers("1. 24 days\n2. 5 days", evidence, "q")).isEmpty();
        assertThat(AnswerChecks.ungroundedNumbers("INR 6,000.00", "INR 6,000 per night", "q")).isEmpty();
        assertThat(AnswerChecks.numbers("Ticket TKT-07 and 1.50")).containsExactly("7", "1.5");
    }
}
