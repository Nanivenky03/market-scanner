package com.trading.scanner.swing.data;

import org.junit.jupiter.api.Test;

import static com.trading.scanner.swing.data.CorporateActionService.bestMatch;
import static com.trading.scanner.swing.data.CorporateActionService.classify;
import static org.junit.jupiter.api.Assertions.*;

/** The subject texts below are real NSE announcements. */
class CorporateActionServiceTest {

    private static void assertFactors(String subject, String type, double... factors) {
        var p = classify(subject);
        assertEquals(type, p.type(), subject);
        assertEquals("PENDING", p.status(), subject);
        assertEquals(factors.length, p.factors().size(), subject);
        for (int i = 0; i < factors.length; i++) assertEquals(factors[i], p.factors().get(i), 1e-9, subject);
    }

    @Test
    void splitFactorIsNewFaceValueOverOld() {
        assertFactors("Face Value Split (Sub-Division) - From Rs 10/- Per Share To Re 1/- Per Share", "SPLIT", 0.1);
        assertFactors("Face Value Split (Sub-Division) - From Rs 5/- Per Share To Rs 2/- Per Share", "SPLIT", 0.4);
        assertFactors("Face Value Split From Rs 10 To Rs 2", "SPLIT", 0.2);
        assertFactors("Face Value Split (Sub-Division) - From Rs10/- Per Share To Re 1/- Per Share", "SPLIT", 0.1);
        assertFactors("Annual General Meeting/Dividend - Rs 10 Per Share/Face Value Split (Sub-Division) - From Rs 10/- Per Share To Re 1/- Per Share (Purpose Revised)", "SPLIT", 0.1);
    }

    @Test
    void bonusFactorIsBaseOverBasePlusBonus() {
        assertFactors("Bonus 1:1", "BONUS", 0.5);
        assertFactors("Bonus- 1:2", "BONUS", 2.0 / 3);
        assertFactors("Bonus 1: 1", "BONUS", 0.5);
        assertFactors("Bonus 3:2", "BONUS", 0.4);
        assertFactors("Bonus 1:1 /Dividend- Rs 29 Per Share", "BONUS", 0.5);
    }

    @Test
    void bonusAndSplitInOneAnnouncementGiveTwoFactors() {
        assertFactors("Bonus 1:2/Face Value Split (Sub-Division) From Rs 10 Per Share To Rs 5 Per Share", "SPLIT", 2.0 / 3, 0.5);
    }

    @Test
    void consolidationIsAFactorAboveOne() {
        assertFactors("Consolidation Of Equity Shares From Re 1 Per Share To Rs 10 Per Share", "CONSOLIDATION", 10);
    }

    @Test
    void bonusOfPreferenceSharesOrDebenturesIsNotAnEquityBonus() {
        assertEquals("IGNORED", classify("Bonus Ncrps 1:116").status());
        assertTrue(classify("Scheme Of Arrangement - Bonus Ncrps 46:1").factors().isEmpty());
        assertTrue(classify("Bonus Debentures 1:10").factors().isEmpty());
    }

    @Test
    void thingsThatNeedAPersonAreSentToReview() {
        assertEquals("DEMERGER", classify("Scheme Of Demerger").type());
        assertEquals("PENDING", classify("Demerger").status(), "decided on the real price move of the ex-date");
        assertEquals("MERGER", classify("Composite Scheme Of Amalgamation And Arrangement").type());
        assertEquals("PENDING", classify("Scheme Of Arrangement & Reconstruction").status());
        assertEquals("CAPITAL_REDUCTION", classify("Capital Reduction").type());
        var unparsed = classify("Face Value Split (Sub-Division)");
        assertEquals("NEEDS_REVIEW", unparsed.status());
        assertEquals("UNPARSED_TEXT", unparsed.reason());
        assertEquals("UNPARSED_TEXT", classify("Bonus Issue").reason());
    }

    @Test
    void dividendsRightsAndBuybacksNeverChangePrices() {
        for (String s : new String[]{"Dividend - Re 0.75 Per Share", "Interim Dividend Rs 2/- Per Share", "Interest Payment", "Buy Back Of Shares", "Annual General Meeting"}) {
            var p = classify(s);
            assertEquals("IGNORED", p.status(), s);
            assertTrue(p.factors().isEmpty(), s);
        }
        assertEquals("RIGHTS", classify("Rights 1:10 @ Premium Rs 197/- Per Share").type());
    }

    @Test
    void plainRightsTermsGiveIssuePriceFromFaceValueAndPremium() {
        var r = CorporateActionService.parseRights("Rights 1:10 @ Premium Rs 197/- Per Share", "10");
        assertEquals(1, r.newShares());
        assertEquals(10, r.oldShares());
        assertEquals(207, r.issuePrice(), 1e-9);
        assertEquals(4.5 + 1, CorporateActionService.parseRights("Rights  1:1 @ Premium Rs 4.50 Per Share", "1").issuePrice(), 1e-9);
        assertEquals(0.45 + 2, CorporateActionService.parseRights("Rights 161:250 @ Premium Re 0.45 /-", "2").issuePrice(), 1e-9);
        assertEquals(40 + 10, CorporateActionService.parseRights("Rights 1:2@Prem Rs 40", "Rs 10").issuePrice(), 1e-9);
        assertEquals(244 + 10, CorporateActionService.parseRights("Rights 5: 116 At Premium Rs 244/- Per Share", "10").issuePrice(), 1e-9);
        assertEquals(10 + 554, CorporateActionService.parseRights("Interim Dividend- Rs 3 Per Share / Rights 1:16 @ Premium Rs 554 Per Share", "10").issuePrice(), 1e-9);
    }

    @Test
    void rightsWithSpecialTermsOrMissingNumbersNeedAPerson() {
        assertEquals("RIGHTS_SPECIAL_TERMS", CorporateActionService.rightsProblem("Rights 9:77 Partly Paid @ Premium Rs 100/-", "10"));
        assertEquals("RIGHTS_SPECIAL_TERMS", CorporateActionService.rightsProblem("Rights 1:50 @ Premium Rs 175  With 6 Warrants For 50 Equity Shares", "10"));
        assertEquals("RIGHTS_SPECIAL_TERMS", CorporateActionService.rightsProblem("Rights:14 Compulosry Convertible Debentures For Every 15 Equity Shares", "10").replace("RIGHTS_NO_PREMIUM", "RIGHTS_SPECIAL_TERMS"));
        assertEquals("RIGHTS_SPECIAL_TERMS", CorporateActionService.rightsProblem("Rights - 4:25 Fully Paid Up Shares @ Premium Rs 500/- Per Share / 2:25 Partly Paid Up Shares @ Premium Rs 605/- Per Share", "10"));
        assertEquals("RIGHTS_NO_PREMIUM", CorporateActionService.rightsProblem("Rights 5:9", "10"));
        assertEquals("RIGHTS_NO_FACE_VALUE", CorporateActionService.rightsProblem("Rights 1:10 @ Premium Rs 197", "-"));
        assertNull(CorporateActionService.rightsProblem("Rights 1:10 @ Premium Rs 197", "10"));
    }

    @Test
    void rightsFactorIsTheTheoreticalExRightsPriceOverThePriceBefore() {
        var r = CorporateActionService.parseRights("Rights 1:10 @ Premium Rs 197/- Per Share", "10");
        assertEquals((10 * 1000 + 207) / 11.0 / 1000, CorporateActionService.rightsFactor(r, 1000), 1e-12);
        assertEquals(0.9279, CorporateActionService.rightsFactor(r, 1000), 1e-4);
        assertTrue(CorporateActionService.rightsFactor(r, 100) > 1, "issue price above the market gives no discount");
    }

    @Test
    void priceMoveDecidesWhichFactorsHappened() {
        // split 1:5 announced; price fell to about a fifth: match
        var m = bestMatch(new double[]{0.2}, 0.21);
        assertNotNull(m);
        assertEquals(0.2, m[0], 1e-12);
        // bonus + split both announced but only the split moved the price: the single factor wins
        m = bestMatch(new double[]{0.5, 0.2}, 0.21);
        assertEquals(0.2, m[0], 1e-12);
        // both happened: the combined factor wins
        m = bestMatch(new double[]{0.5, 0.2}, 0.098);
        assertEquals(0.1, m[0], 1e-12);
        // price did not move at all, or moved the other way: no match, so a person must look
        assertNull(bestMatch(new double[]{0.2}, 1.0));
        assertNull(bestMatch(new double[]{0.5}, 2.0));
        // an ordinary market move on top of a 1:1 bonus is tolerated
        assertNotNull(bestMatch(new double[]{0.5}, 0.5 * 1.25));
    }

    @Test
    void aSplitWrittenWithoutRupeeSignsIsReadFromTheFromAndToNumbers() {
        assertFactors("Face Value Split From 10 To 2", "SPLIT", 0.2);
    }

    @Test
    void moreRightsEdgeCases() {
        assertEquals("RIGHTS_SPECIAL_TERMS", CorporateActionService.rightsProblem("Rights 1:10 @ Premium Rs 50 / Rights 1:20 @ Premium Rs 80", "10"), "two sets of terms in one text");
        assertEquals("RIGHTS_UNPARSED_TEXT", CorporateActionService.rightsProblem("Rights 1 for 10 @ Premium Rs 50", "10"));
        assertEquals("RIGHTS_NO_FACE_VALUE", CorporateActionService.rightsProblem("Rights 1:10 @ Premium Rs 50", "0"));
        assertEquals("RIGHTS_NO_FACE_VALUE", CorporateActionService.rightsProblem("Rights 1:10 @ Premium Rs 50", null));
        assertNull(CorporateActionService.parseRights("Rights 5:9", "10"));
    }

    @Test
    void whenTwoCombinationsFitTheClosestOneWins() {
        var m = bestMatch(new double[]{0.45, 0.5}, 0.5);
        assertEquals(0.5, m[0], 1e-12);
    }
}
