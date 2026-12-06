package com.offlinepay.repository;

import com.offlinepay.model.User;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface UserRepository extends JpaRepository<User, String> {
    Optional<User> findByEmail(String email);
    boolean existsByEmail(String email);
    List<User> findAllByOrderByCreatedAtDesc();
    long countByUnderReviewTrue();

    /**
     * B2: when the user's phone last received the revocation list. A projection, not the entity:
     * settlement reads this BEFORE taking its row locks, and a loaded entity would be handed back
     * stale by the later locked read (the persistence context keeps the first copy).
     */
    @Query("SELECT u.lastSyncAt FROM User u WHERE u.id = :id")
    Optional<Instant> findLastSyncAt(@Param("id") String id);

    @Modifying
    @Query("UPDATE User u SET u.lastSyncAt = :at WHERE u.id = :id")
    void markSynced(@Param("id") String id, @Param("at") Instant at);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT u FROM User u WHERE u.id = :id")
    Optional<User> findByIdForUpdate(@Param("id") String id);
}
