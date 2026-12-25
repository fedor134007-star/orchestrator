package com.example.transaction_service.repository;

import com.example.transaction_service.entity.WalletEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

public interface WalletRepository extends JpaRepository<WalletEntity, UUID> {

    List<WalletEntity> findByUserUidOrderByCreatedAtAsc(UUID userUid);

    /** Кошелёк владельца: чужой кошелёк возвращает пустой Optional (404 для клиента). */
    java.util.Optional<WalletEntity> findByUidAndUserUid(UUID uid, UUID userUid);

    /** Есть ли уже кошелёк этого типа у пользователя. */
    boolean existsByUserUidAndWalletTypeUid(UUID userUid, UUID walletTypeUid);

    /** Блокировка кошелька владельца: сериализует confirm-операции по одному кошельку. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select w from WalletEntity w where w.uid = :uid and w.userUid = :userUid")
    java.util.Optional<WalletEntity> findByUidAndUserUidForUpdate(@Param("uid") UUID uid,
                                                                  @Param("userUid") UUID userUid);

    /**
     * Условное списание: остаток и статус проверяются в самом UPDATE,
     * поэтому гонка двух списаний не уводит баланс в минус.
     *
     * @return число обновлённых строк (0 — средств/активности не хватило)
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update WalletEntity w
               set w.balance = w.balance - :amount,
                   w.modifiedAt = :now
             where w.uid = :uid
               and w.userUid = :userUid
               and w.status = 'ACTIVE'
               and w.balance >= :amount
            """)
    int debit(@Param("uid") UUID uid,
              @Param("userUid") UUID userUid,
              @Param("amount") BigDecimal amount,
              @Param("now") OffsetDateTime now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update WalletEntity w
               set w.balance = w.balance + :amount,
                   w.modifiedAt = :now
             where w.uid = :uid
               and w.userUid = :userUid
               and w.status = 'ACTIVE'
            """)
    int credit(@Param("uid") UUID uid,
               @Param("userUid") UUID userUid,
               @Param("amount") BigDecimal amount,
               @Param("now") OffsetDateTime now);
}
