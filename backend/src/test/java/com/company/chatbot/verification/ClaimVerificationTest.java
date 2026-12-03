package com.company.chatbot.verification;

import com.company.chatbot.llm.PromptBuilderConstants;
import com.company.chatbot.rag.IndexedChunk;
import com.company.chatbot.rag.VectorStore;
import com.company.chatbot.verification.AnswerVerification.ClaimResult;
import com.company.chatbot.verification.AnswerVerification.Outcome;
import com.company.chatbot.verification.ClaimExtractor.Claim;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Deterministic scenarios of claim extraction, evidence matching and the answer-level policy (no Spring, no LLM). */
class ClaimVerificationTest {

    static final IndexedChunk ANNUAL = chunk("l1", "Leave.txt", "Annual Leave",
            "Eligible employees receive 24 working days of annual leave per calendar year.");
    static final IndexedChunk CARRY = chunk("l2", "Leave.txt", "Carry Forward",
            "Up to 5 unused annual leave days may be carried into the following calendar year.");
    static final IndexedChunk EXPENSE = chunk("e1", "Expense.txt", "Submission Deadline",
            "Expense claims should normally be submitted within 10 calendar days of the expense.");
    static final IndexedChunk HOTEL = chunk("t1", "Travel.txt", "Domestic Hotel Reimbursement",
            "Up to INR 6,000 per night, excluding applicable taxes, for eligible domestic business travel.");
    static final IndexedChunk PASSWORDS = chunk("s1", "Security.txt", "Passwords",
            "Passwords must not be shared with other people.");
    /** An outdated document that disagrees with Leave.txt. */
    static final IndexedChunk OLD_ANNUAL = chunk("h1", "Handbook_2019.txt", "Annual Leave",
            "Eligible employees receive 20 working days of annual leave per calendar year.");
    static final List<IndexedChunk> KB = List.of(ANNUAL, CARRY, EXPENSE, HOTEL, PASSWORDS, OLD_ANNUAL);

    final VerificationProperties props = new VerificationProperties();
    final ClaimVerifier verifier = new ClaimVerifier(store(), props);
    final VerificationPolicy policy = new VerificationPolicy(verifier, props);

    // ---- claim extraction ----

    @Test
    void extractionSkipsNonFactualTextAndKeepsConditionsAttached() {
        List<Claim> claims = ClaimExtractor.extract("Hi there! Great question. "
                + "Eligible employees receive 24 working days of annual leave per calendar year. "
                + "Do you want to know more? Let me know if you have other questions.\nSources: Leave.txt");
        assertThat(claims).extracting(Claim::text)
                .containsExactly("Eligible employees receive 24 working days of annual leave per calendar year.");

        List<Claim> conditional = ClaimExtractor.extract(
                "Confidential information must not be pasted into external AI services unless the service and use case have been approved.");
        assertThat(conditional).hasSize(1);   // the "and" inside the condition does not split it

        assertThat(ClaimExtractor.extract(PromptBuilderConstants.NOT_FOUND)).isEmpty();
        assertThat(ClaimExtractor.extract("Sure! Happy to help.")).isEmpty();
    }

    @Test
    void multipleClaimsInOneSentenceAreSplitButCompoundSubjectsAreNot() {
        List<Claim> two = ClaimExtractor.extract("You receive 24 working days of annual leave per calendar year, "
                + "and up to 5 unused days may be carried into the following calendar year.");
        assertThat(two).hasSize(2);
        assertThat(two.get(0).sentence()).isEqualTo(two.get(1).sentence());

        List<Claim> one = ClaimExtractor.extract("Hotels and meals are reimbursed for domestic business travel.");
        assertThat(one).hasSize(1);

        List<Claim> list = ClaimExtractor.extract("- Annual leave is 24 working days.\n- Sick leave is 12 working days.");
        assertThat(list).hasSize(2);
        List<Claim> decimal = ClaimExtractor.extract("The allowance is 1.5 days per month, e.g. for travel days.");
        assertThat(decimal).hasSize(1);
    }

    // ---- outcomes ----

    @Test
    void directlySupportedClaimCarriesTraceableEvidence() {
        AnswerVerification v = verify("Eligible employees receive 24 working days of annual leave per calendar year.", ANNUAL);
        ClaimResult r = v.claims().get(0);
        assertThat(r.outcome()).isEqualTo(Outcome.SUPPORTED);
        assertThat(r.confidence()).isEqualTo("HIGH");
        assertThat(r.strength()).isEqualTo(1.0);
        assertThat(r.evidence()).singleElement().satisfies(e -> {
            assertThat(e.chunkId()).isEqualTo("l1");
            assertThat(e.source()).isEqualTo("Leave.txt");
            assertThat(e.section()).isEqualTo("Annual Leave");
            assertThat(ANNUAL.content()).contains(e.excerpt());   // quoted from the chunk, never invented
            assertThat(e.relation()).isEqualTo("SUPPORTS");
        });
        assertThat(r.citedSource()).isTrue();
        assertThat(v.status()).isEqualTo("VERIFIED");
        assertThat(v.method()).contains("not semantic");
    }

    @Test
    void sharedKeywordsAloneAreNotSupport() {
        AnswerVerification v = verify("Annual leave requests are processed by the payroll team every calendar year.", ANNUAL);
        assertThat(v.claims().get(0).outcome()).isIn(Outcome.UNSUPPORTED, Outcome.PARTIALLY_SUPPORTED);
        assertThat(v.claims().get(0).outcome()).isNotEqualTo(Outcome.SUPPORTED);
    }

    @Test
    void overstatedObligationIsOnlyPartiallySupported() {
        AnswerVerification v = verify("Expense claims must be submitted within 10 calendar days of the expense.", EXPENSE);
        ClaimResult r = v.claims().get(0);
        assertThat(r.outcome()).isEqualTo(Outcome.PARTIALLY_SUPPORTED);
        assertThat(r.explanation()).contains("required");
    }

    @Test
    void numericMismatchIsContradictedWithBothValuesExplained() {
        AnswerVerification v = verify("Up to 10 unused annual leave days may be carried into the following calendar year.", CARRY);
        ClaimResult r = v.claims().get(0);
        assertThat(r.outcome()).isEqualTo(Outcome.CONTRADICTED);
        assertThat(r.explanation()).contains("5").contains("10");
        assertThat(r.evidence().get(0).relation()).isEqualTo("CONTRADICTS");
        assertThat(v.status()).isEqualTo("CONTRADICTED");

        // rate, currency and day-kind mismatches are contradictions too
        assertThat(verify("Hotel reimbursement is up to INR 6,000 per day for domestic business travel.", HOTEL)
                .claims().get(0).outcome()).isEqualTo(Outcome.CONTRADICTED);
        assertThat(verify("Expense claims should normally be submitted within 10 business days of the expense.", EXPENSE)
                .claims().get(0).outcome()).isEqualTo(Outcome.CONTRADICTED);
        // the same amount written differently is support
        assertThat(verify("Domestic hotel reimbursement is up to INR 6000 per night, excluding applicable taxes.", HOTEL)
                .claims().get(0).outcome()).isEqualTo(Outcome.SUPPORTED);
    }

    @Test
    void flippedNegationAndAntonymsAreContradicted() {
        assertThat(verify("Passwords may be shared with other people.", PASSWORDS).claims().get(0).outcome())
                .isEqualTo(Outcome.CONTRADICTED);
        assertThat(verify("Domestic hotel reimbursement is up to INR 6,000 per night, including applicable taxes.", HOTEL)
                .claims().get(0).outcome()).isEqualTo(Outcome.CONTRADICTED);
    }

    @Test
    void claimWithNoEvidenceIsUnsupported() {
        AnswerVerification v = verify("Employees receive a monthly internet allowance of INR 1,000.", ANNUAL, PASSWORDS);
        ClaimResult r = v.claims().get(0);
        assertThat(r.outcome()).isEqualTo(Outcome.UNSUPPORTED);
        assertThat(r.evidence()).isEmpty();
        assertThat(v.status()).isEqualTo("UNVERIFIED");
    }

    @Test
    void conceptMissingFromTheKnowledgeBaseBlocksSupport() {
        ClaimResult r = verify("Interns receive 24 working days of annual leave per calendar year.", ANNUAL).claims().get(0);
        assertThat(r.outcome()).isEqualTo(Outcome.PARTIALLY_SUPPORTED);
        assertThat(r.explanation()).contains("intern");
    }

    @Test
    void missingEvidenceMakesClaimsUnverifiable() {
        AnswerVerification v = verifier.verify("Eligible employees receive 24 working days of annual leave per calendar year.",
                List.of(), List.of(), true);
        assertThat(v.claims().get(0).outcome()).isEqualTo(Outcome.UNVERIFIABLE);
        assertThat(v.claims().get(0).explanation()).contains("No retrieved evidence");
    }

    @Test
    void conflictingSourceDocumentsAreReportedNotResolved() {
        AnswerVerification v = verify("Eligible employees receive 24 working days of annual leave per calendar year.", ANNUAL, OLD_ANNUAL);
        ClaimResult r = v.claims().get(0);
        assertThat(r.outcome()).isEqualTo(Outcome.UNVERIFIABLE);
        assertThat(r.explanation()).contains("disagree").contains("Leave.txt").contains("Handbook_2019.txt");
        assertThat(r.evidence()).extracting(AnswerVerification.Evidence::relation).containsExactly("SUPPORTS", "CONTRADICTS");
    }

    @Test
    void mixedAnswerIsPartiallyVerifiedClaimByClaim() {
        AnswerVerification v = verify("Eligible employees receive 24 working days of annual leave per calendar year. "
                + "Unused leave is paid out in cash at the end of the year.", ANNUAL, CARRY);
        assertThat(v.claims()).extracting(ClaimResult::outcome).containsExactly(Outcome.SUPPORTED, Outcome.UNSUPPORTED);
        assertThat(v.status()).isEqualTo("PARTIALLY_VERIFIED");
        assertThat(v.count(Outcome.SUPPORTED)).isEqualTo(1);
        assertThat(v.flagged()).isEqualTo(1);
    }

    // ---- citations ----

    @Test
    void citationsAreAlignedWithTheClaimsTheySupport() {
        // cites Expense.txt (supports nothing here) but not Leave.txt (which supports the claim)
        AnswerVerification v = verifier.verify("Eligible employees receive 24 working days of annual leave per calendar year.",
                List.of(ANNUAL, EXPENSE), List.of("Expense.txt"), false);
        assertThat(v.claims().get(0).citedSource()).isFalse();
        assertThat(v.citations().citedWithoutSupport()).containsExactly("Expense.txt");
        assertThat(v.citations().supportNotCited()).containsExactly("Leave.txt");
        assertThat(v.citations().inferred()).isFalse();
    }

    // ---- answer-level policy ----

    @Test
    void qualifyAppendsANoteAndPreservesSupportedText() {
        String answer = "Eligible employees receive 24 working days of annual leave per calendar year. "
                + "Up to 10 unused annual leave days may be carried into the following calendar year.";
        VerificationPolicy.Decision d = policy.apply(answer, "ANSWERED", List.of(ANNUAL, CARRY), List.of("Leave.txt"), false);
        assertThat(d.status()).isEqualTo("ANSWERED");
        assertThat(d.answer()).startsWith(answer).contains(VerificationPolicy.NOTE_PREFIX)
                .contains("conflicts with Leave.txt (Carry Forward)").contains("Up to 5 unused");
        assertThat(d.verification().action()).isEqualTo("QUALIFIED");
        assertThat(d.verification().originalAnswer()).isEqualTo(answer);
    }

    @Test
    void verifiedAnswerIsLeftUnchanged() {
        String answer = "Eligible employees receive 24 working days of annual leave per calendar year.";
        VerificationPolicy.Decision d = policy.apply(answer, "ANSWERED", List.of(ANNUAL), List.of("Leave.txt"), false);
        assertThat(d.answer()).isEqualTo(answer);
        assertThat(d.verification().action()).isEqualTo("NONE");
    }

    @Test
    void answerIsWithheldOnlyWhenEveryClaimIsContradicted() {
        String answer = "Up to 10 unused annual leave days may be carried into the following calendar year.";
        VerificationPolicy.Decision d = policy.apply(answer, "ANSWERED", List.of(CARRY), List.of("Leave.txt"), false);
        assertThat(d.status()).isEqualTo("NOT_FOUND");
        assertThat(d.answer()).startsWith(PromptBuilderConstants.NOT_FOUND).contains("withheld");
        assertThat(d.verification().action()).isEqualTo("WITHHELD");
        assertThat(d.verification().originalStatus()).isEqualTo("ANSWERED");
    }

    @Test
    void abstentionsAreNotVerifiedAndAnnotateNeverChangesText() {
        assertThat(policy.apply(PromptBuilderConstants.NOT_FOUND, "NOT_FOUND", List.of(ANNUAL), List.of(), true).verification()).isNull();

        props.setPolicy(VerificationProperties.Policy.ANNOTATE);
        String wrong = "Up to 10 unused annual leave days may be carried into the following calendar year.";
        VerificationPolicy.Decision d = policy.apply(wrong, "ANSWERED", List.of(CARRY), List.of("Leave.txt"), false);
        assertThat(d.answer()).isEqualTo(wrong);
        assertThat(d.status()).isEqualTo("ANSWERED");
        assertThat(d.verification().status()).isEqualTo("CONTRADICTED");

        props.setPolicy(VerificationProperties.Policy.OFF);
        assertThat(policy.apply(wrong, "ANSWERED", List.of(CARRY), List.of(), false).verification()).isNull();
    }

    @Test
    void verifierFailureIsSafeAndExplicit() {
        ClaimVerifier broken = mock(ClaimVerifier.class);
        when(broken.verify(any(), any(), any(), anyBoolean())).thenThrow(new IllegalStateException("boom"));
        VerificationPolicy p = new VerificationPolicy(broken, props);
        VerificationPolicy.Decision d = p.apply("Some answer about leave days.", "ANSWERED", List.of(ANNUAL), List.of(), false);
        assertThat(d.status()).isEqualTo("ANSWERED");
        assertThat(d.answer()).startsWith("Some answer about leave days.").contains(VerificationPolicy.ERROR_NOTE);
        assertThat(d.verification().status()).isEqualTo("ERROR");

        StackOverflowError deep = new StackOverflowError();
        org.mockito.Mockito.doThrow(deep).when(broken).verify(any(), any(), any(), anyBoolean());
        assertThat(p.apply("Another answer.", "ANSWERED", List.of(), List.of(), false).verification().status()).isEqualTo("ERROR");
    }

    @Test
    void workIsBoundedPerAnswer() {
        props.setMaxClaims(2);
        StringBuilder many = new StringBuilder();
        for (int i = 0; i < 5; i++) {
            many.append("Eligible employees receive 24 working days of annual leave per calendar year. ");
        }
        AnswerVerification v = verify(many.toString(), ANNUAL);
        assertThat(v.claims()).hasSize(5);
        assertThat(v.claims().subList(2, 5)).allSatisfy(r -> {
            assertThat(r.outcome()).isEqualTo(Outcome.UNVERIFIABLE);
            assertThat(r.explanation()).contains("Not checked");
        });

        props.setMaxClaims(25);
        props.setMaxAnswerChars(80);
        AnswerVerification truncated = verify(many.toString(), ANNUAL);
        assertThat(truncated.claims().get(truncated.claims().size() - 1).explanation()).contains("longer than 80");
        assertThat(truncated.status()).isEqualTo("PARTIALLY_VERIFIED");
    }

    private AnswerVerification verify(String answer, IndexedChunk... chunks) {
        Set<String> cited = new java.util.LinkedHashSet<>();
        for (IndexedChunk c : chunks) cited.add(c.sourceFile());
        return verifier.verify(answer, List.of(chunks), cited, false);
    }

    private static VectorStore store() {
        VectorStore s = mock(VectorStore.class);
        when(s.all()).thenReturn(KB);
        return s;
    }

    static IndexedChunk chunk(String id, String source, String section, String content) {
        return new IndexedChunk(id, source, source.replace(".txt", ""), section, 0, content, 20, new float[0], Set.of());
    }
}
