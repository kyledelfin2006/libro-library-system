import type { ChipTone } from '../components/ui';
import type { LoanOutcome, LoanResponse } from '../api/types';

/**
 * How the borrowing history names each outcome. A late return and a loan still out past due both read "Overdue";
 * the Returned column tells them apart. The outcome comes from the server, never from the browser clock.
 */
export const OUTCOME_LABEL: Record<LoanOutcome, string> = {
  ON_LOAN: 'On loan',
  OVERDUE: 'Overdue',
  RETURNED_ON_TIME: 'Successful',
  RETURNED_LATE: 'Overdue',
  LOST: 'Lost',
};

export const OUTCOME_TONE: Record<LoanOutcome, ChipTone> = {
  ON_LOAN: 'active',
  OVERDUE: 'overdue',
  RETURNED_ON_TIME: 'returned',
  RETURNED_LATE: 'overdue',
  LOST: 'lost',
};

/** The Returned column: the return date, or why there is none. */
export function returnedLabel(loan: Pick<LoanResponse, 'returnedAt' | 'outcome'>, format: (local: string) => string): string {
  if (loan.returnedAt) return format(loan.returnedAt);
  return loan.outcome === 'LOST' ? 'Lost' : 'Not returned';
}
