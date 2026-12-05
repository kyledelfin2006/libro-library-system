import type { components } from './schema';

type Schemas = components['schemas'];
type RequiredFields<T, K extends keyof T> = T & Required<Pick<T, K>>;

export type UserRole = NonNullable<Schemas['UserResponseDTO']['userRole']>;
export type UserCourse = NonNullable<Schemas['UserCreateRequestDTO']['userCourse']>;
export type UserITMajor = NonNullable<Schemas['UserCreateRequestDTO']['major']>;

// Springdoc leaves some response properties optional even though the API always supplies them.
export type TokenResponse = RequiredFields<Schemas['TokenResponseDTO'],
  'accessToken' | 'tokenType' | 'expiresIn' | 'mustChangePassword'>;
export type UserResponse = RequiredFields<Schemas['UserResponseDTO'],
  'universityId' | 'firstName' | 'lastName' | 'email' | 'userRole' | 'mustChangePassword'>;
export type SignupRequest = Omit<Schemas['UserCreateRequestDTO'], 'userRole' | 'userCourse'> & {
  userCourse: UserCourse;
};
export type LoginRequest = Schemas['LoginRequestDTO'];
export type PasswordChangeRequest = Schemas['PasswordChangeRequestDTO'];
export type BookResponse = RequiredFields<Schemas['BookResponseDTO'], 'id' | 'title' | 'author' | 'genre'>;
export type LoanResponse = RequiredFields<Schemas['LoanResponseDTO'],
  'loanId' | 'bookId' | 'bookTitle' | 'borrowedAt' | 'dueAt' | 'status' | 'overdue' | 'outcome'>;
export type LoanOutcome = LoanResponse['outcome'];
/** A loan's fine in PHP; the API sends null when the loan carries no fine. */
export type LoanFine = RequiredFields<Schemas['FineDTO'], 'amount' | 'settled'>;
/** Borrower dashboard totals (GET /app/loans/me/summary); balance is in PHP. */
export type BorrowerSummary = RequiredFields<Schemas['BorrowerSummaryDTO'],
  'lifetimeBorrowedCount' | 'activeLoanCount' | 'overdueLoanCount' | 'balance' | 'currency' | 'asOf'>;
export type ErrorBody = Schemas['ErrorResponse'];
export type BuildInfo = RequiredFields<Schemas['BuildInfoDTO'], 'version' | 'buildTime' | 'commit' | 'environment'>;

/** Spring Data page as the API serializes it, with the fields the UI reads made required. */
export interface Page<T> {
  content: T[];
  number: number;
  size: number;
  totalElements: number;
  totalPages: number;
}

export type BookRequest = Schemas['BookRequestDTO'];
export type LoanStatus = NonNullable<LoanResponse['status']>;

/** Library statistics snapshot (GET /app/books/stats). */
export interface LibraryStatistics {
  totalBooks: number;
  totalReplacementCost: number;
  highestReplacementCostBook: BookResponse | null;
}

/** One Monday-start Manila week of checkouts and returns (GET /app/loans/activity). */
export interface WeeklyActivity {
  weekStart: string;
  checkouts: number;
  returns: number;
}

/** A most-borrowed title group (GET /app/loans/top-titles). */
export interface TopTitle {
  title: string;
  author: string;
  checkouts: number;
}
