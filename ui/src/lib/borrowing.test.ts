import { formatShortDate } from './dates';
import { OUTCOME_LABEL, OUTCOME_TONE, returnedLabel } from './loanOutcome';
import { formatPeso } from './money';

describe('borrowing history formatting', () => {
  it('formats PHP with the peso sign, grouping, and two decimals', () => {
    expect(formatPeso(0)).toBe('₱0.00');
    expect(formatPeso(35)).toBe('₱35.00');
    expect(formatPeso(1234.5)).toBe('₱1,234.50');
  });

  it('formats dates as month-day-year from the Manila string, without the browser time zone', () => {
    expect(formatShortDate('2006-12-01T10:00:00')).toBe('12-1-2006');
    // Late evening Manila time stays on its own calendar day.
    expect(formatShortDate('2007-01-29T23:59:00')).toBe('1-29-2007');
  });

  it('labels on-time returns Successful and late returns Overdue', () => {
    expect(OUTCOME_LABEL.RETURNED_ON_TIME).toBe('Successful');
    expect(OUTCOME_LABEL.RETURNED_LATE).toBe('Overdue');
    expect(OUTCOME_LABEL.OVERDUE).toBe('Overdue');
    expect(OUTCOME_LABEL.ON_LOAN).toBe('On loan');
    expect(OUTCOME_LABEL.LOST).toBe('Lost');
    expect(OUTCOME_TONE.RETURNED_LATE).toBe('overdue');
    expect(OUTCOME_TONE.RETURNED_ON_TIME).toBe('returned');
  });

  it('explains a missing return date', () => {
    expect(returnedLabel({ returnedAt: '2006-12-05T09:00:00', outcome: 'RETURNED_ON_TIME' }, formatShortDate)).toBe('12-5-2006');
    expect(returnedLabel({ returnedAt: null, outcome: 'OVERDUE' } as never, formatShortDate)).toBe('Not returned');
    expect(returnedLabel({ returnedAt: null, outcome: 'LOST' } as never, formatShortDate)).toBe('Lost');
  });
});
