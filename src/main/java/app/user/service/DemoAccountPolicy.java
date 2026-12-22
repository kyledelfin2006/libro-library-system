package app.user.service;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Knows which accounts are public demo accounts whose password is published on purpose.
 * <p>
 * Anyone may sign in to such an account, so its owner-side changes are frozen: otherwise the first visitor could
 * change the password, edit the profile, or delete the account and lock every later visitor out. The list comes from
 * {@code libro.demo.locked-accounts} ({@code LIBRO_DEMO_LOCKED_ACCOUNTS}) and is empty by default.
 * </p>
 */
@Component
public class DemoAccountPolicy {

    private final Set<String> lockedIds;

    /**
     * Creates the policy.
     *
     * @param lockedIds university IDs of public demo accounts; blank entries are ignored
     */
    public DemoAccountPolicy(@Value("${libro.demo.locked-accounts:}") List<String> lockedIds) {
        this.lockedIds = lockedIds == null ? Set.of() : lockedIds.stream()
                .map(String::trim)
                .filter(id -> !id.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }

    /**
     * Tells whether the account is a locked public demo account.
     *
     * @param universityId normalized university ID
     * @return true when owner-side changes must be refused
     */
    public boolean isLocked(String universityId) {
        return lockedIds.contains(universityId);
    }
}
