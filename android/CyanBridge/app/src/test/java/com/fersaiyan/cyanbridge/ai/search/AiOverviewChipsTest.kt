package com.fersaiyan.cyanbridge.ai.search

import org.junit.Assert.assertEquals
import org.junit.Test

class AiOverviewChipsTest {
    @Test
    fun `an abbreviation is not a sentence end`() {
        val lead = "The next U.S. federal holiday is Christmas Day, on Friday, December 25, 2026"
        assertEquals(lead, AiOverviewChips.strip(lead))
        assertEquals("Prices rose 3.5% in the U.S.", AiOverviewChips.strip("Prices rose 3.5% in the U.S."))
        assertEquals("Dr. Silva sees patients on Mondays", AiOverviewChips.strip("Dr. Silva sees patients on Mondays"))
    }

    @Test
    fun `source chips after the last sentence are removed`() {
        assertEquals(
            "O próximo feriado nacional é o Natal, nos Estados Unidos.",
            AiOverviewChips.strip("O próximo feriado nacional é o Natal, nos Estados Unidos. InfoMoney +"),
        )
        assertEquals("It falls on Friday in 2026.", AiOverviewChips.strip("It falls on Friday in 2026. Wikipedia +3"))
        assertEquals("It is a federal holiday.", AiOverviewChips.strip("It is a federal holiday. The White House +2"))
        assertEquals("The next holiday is Christmas.", AiOverviewChips.strip("The next holiday is Christmas. Wikipedia"))
        // A marked chip right after an abbreviation still goes.
        assertEquals("Christmas is the next holiday in the U.S.", AiOverviewChips.strip("Christmas is the next holiday in the U.S. OPM.gov +1"))
    }

    @Test
    fun `real text after a sentence is kept`() {
        val lead = "Christmas is next. It falls on a Friday this year"
        assertEquals(lead, AiOverviewChips.strip(lead))
        assertEquals("Washington, D.C.", AiOverviewChips.strip("Washington, D.C."))
    }

    /** Overview texts as live Google rendered them on the emulator (2026-12-02), "⏎" for the line breaks. */
    private fun lines(text: String) = text.replace(" ⏎ ", "\n").replace("⏎", "\n")

    @Test
    fun `the lead joins the highlighted answer and stops at the first sentence end`() {
        assertEquals(
            "The U.S. federal minimum wage is \$7.25 per hour for covered nonexempt employees under the Fair Labor " +
                "Standards Act (FLSA). It has remained at this rate since July 2009.",
            AiOverviewLead.from(lines(
                "The U.S. federal minimum wage is  ⏎ [Highlight start] ⏎ \$7.25 per hour ⏎ [Highlight end] ⏎  for covered " +
                    "nonexempt employees under the Fair Labor Standards Act (FLSA). It has remained at this rate since July 2009. ⏎ " +
                    "U.S. Department of Labor (.gov) ⏎  +2 ⏎ Key federal wage details include: ⏎ Tipped employees: \$2.13 per hour",
            )),
        )
        // The final period on a line of its own.
        assertEquals(
            "Mount Everest has an official elevation of 8,848.86 meters (29,031.7 feet) above sea level.",
            AiOverviewLead.from(lines(
                "Mount Everest has an official elevation of  ⏎ [Highlight start] ⏎ 8,848.86 meters (29,031.7 feet) above sea " +
                    "level ⏎ [Highlight end] ⏎ . ⏎ Official measurement: Jointly announced by Nepal and China in December 2020.",
            )),
        )
        assertEquals(
            "The next national holiday in Brazil is Christmas Day (Natal) on Friday, December 25, 2026.",
            AiOverviewLead.from(lines(
                "The next national holiday in Brazil is  ⏎ [Highlight start] ⏎ Christmas Day (Natal) ⏎ [Highlight end] ⏎  on " +
                    "Friday, December 25, 2026. ⏎ Nager.Holidays ⏎  +1 ⏎ A couple of extra dates to keep in mind",
            )),
        )
        // A one-line lead stays as it was; an abbreviation at a line end does not end it.
        assertEquals(
            "The current United States Secretary of State is Marco Rubio, who took office on January 21, 2025.",
            AiOverviewLead.from(lines(
                "The current United States Secretary of State is Marco Rubio, who took office on January 21, 2025. ⏎ " +
                    "U.S. Embassy & Consulates in South Africa (.gov) ⏎ Role: Chief foreign affairs adviser",
            )),
        )
        assertEquals(
            "The next federal holiday in the U.S. is Christmas Day.",
            AiOverviewLead.from(lines("The next federal holiday in the U.S. ⏎ is Christmas Day. ⏎ OPM.gov ⏎ +1")),
        )
        // Still streaming: a source chip's lines never join an unfinished lead.
        assertEquals("Prices rose 3%", AiOverviewLead.from(lines("Prices rose 3% ⏎ Reuters ⏎ +2 ⏎ More text.")))
    }
}
