import { keepPreviousData, useQuery } from '@tanstack/react-query';
import { useState } from 'react';
import { Link } from 'react-router-dom';
import { LOAN_SORT_FIELDS, myLoanHistory, type LoanSortField } from '../api/loans';
import type { LoanResponse } from '../api/types';
import { formatShortDate } from '../lib/dates';
import { OUTCOME_LABEL, OUTCOME_TONE, returnedLabel } from '../lib/loanOutcome';
import { formatPeso } from '../lib/money';
import { Chip, EmptyState, ErrorState, Pagination, Skeleton } from './ui';

const SORT_LABELS: Record<LoanSortField, string> = {
  borrowedAt: 'Borrowed date',
  dueAt: 'Due date',
  returnedAt: 'Returned date',
  status: 'Status',
};

/** "₱15.00 fine", with how staff settled it once they have. */
function FineNote({ loan }: { loan: LoanResponse }) {
  const fine = loan.fine;
  if (!fine?.amount) return null;
  const settled = fine.settlement === 'WAIVED' ? ', waived' : fine.settled ? ', paid' : '';
  return <span className="field-hint"> {formatPeso(fine.amount)} fine{settled}</span>;
}

/**
 * The caller's borrowing history, newest first: book name, borrowed and returned dates (M-D-YYYY), and outcome.
 * Sorting offers only the API's allowed fields; paging uses the server's page metadata.
 */
export function BorrowingHistoryTable() {
  const [page, setPage] = useState(0);
  const [size, setSize] = useState(12);
  const [sort, setSort] = useState<LoanSortField>('borrowedAt');
  const [dir, setDir] = useState<'asc' | 'desc'>('desc');
  const history = useQuery({
    queryKey: ['loanHistory', page, size, sort, dir],
    queryFn: () => myLoanHistory(page, size, sort, dir),
    placeholderData: keepPreviousData,
  });

  return (
    <>
      <div className="toolbar">
        <div className="field">
          <label htmlFor="loan-sort">Sort by</label>
          <select
            id="loan-sort"
            value={`${sort},${dir}`}
            onChange={(e) => {
              const [s, d] = e.target.value.split(',') as [LoanSortField, 'asc' | 'desc'];
              setSort(s);
              setDir(d);
              setPage(0);
            }}
          >
            {LOAN_SORT_FIELDS.flatMap((f) => [
              <option key={`${f}d`} value={`${f},desc`}>{SORT_LABELS[f]}, newest first</option>,
              <option key={`${f}a`} value={`${f},asc`}>{SORT_LABELS[f]}, oldest first</option>,
            ])}
          </select>
        </div>
      </div>
      {history.isPending ? (
        <Skeleton height={160} />
      ) : history.isError && !history.data ? (
        <ErrorState error={history.error} onRetry={() => void history.refetch()} />
      ) : history.data && history.data.content.length === 0 ? (
        <EmptyState title="No loan history yet." />
      ) : history.data ? (
        <>
          <table className="loan-table record-cards">
            <thead>
              <tr>
                <th scope="col">Book Name</th>
                <th scope="col">Borrowed</th>
                <th scope="col">Returned</th>
                <th scope="col">Status</th>
              </tr>
            </thead>
            <tbody>
              {history.data.content.map((l) => (
                <tr key={l.loanId}>
                  <th scope="row" data-label="Book Name"><Link to={`/catalog/${l.bookId}`}>{l.bookTitle}</Link></th>
                  <td data-label="Borrowed">{formatShortDate(l.borrowedAt)}</td>
                  <td data-label="Returned">{returnedLabel(l, formatShortDate)}</td>
                  <td data-label="Status">
                    <Chip tone={OUTCOME_TONE[l.outcome]}>{OUTCOME_LABEL[l.outcome]}</Chip>
                    <FineNote loan={l} />
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
          <Pagination
            page={history.data.number}
            size={history.data.size}
            total={history.data.totalElements}
            onPage={setPage}
            onSize={(s) => {
              setSize(s);
              setPage(0);
            }}
          />
        </>
      ) : null}
    </>
  );
}
