-- Swing go-live cleanup, run once after the history load and its rights phase (before the first start with swing on).
-- The history load leaves about two dozen old rights issues (2016 onward) that the rules could not read (special terms, no premium, price mismatch) as NEEDS_REVIEW.
-- Left like that they would sit in the screen's banner and the newsletter for ever and keep those stocks out of the strategy's purchases. Their prices stay as loaded (not adjusted).
-- Anything newer than 45 days stays open for the owner.
UPDATE swing.corporate_actions
   SET action_status = 'IGNORED', review_note = 'history before go-live: left unadjusted', reviewed_by = 'GO_LIVE', reviewed_at = now(), updated_at = now()
 WHERE action_status = 'NEEDS_REVIEW' AND ex_date < current_date - 45 AND NOT held_by_portfolio;
SELECT count(*) AS still_open_for_the_owner FROM swing.corporate_actions WHERE action_status = 'NEEDS_REVIEW';
