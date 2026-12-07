package jp.co.translacat.global.jpa;

import jakarta.persistence.Column;
import jakarta.persistence.MappedSuperclass;
import jakarta.persistence.PreUpdate;
import jp.co.translacat.global.utils.SecurityUtil;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.LocalDateTime;

@Slf4j
@Getter
@MappedSuperclass
public class BaseAuditable extends Base {
    @Column(length = 50) protected String updatedBy;

    @Column(nullable = false) @UpdateTimestamp protected LocalDateTime updatedAt;

    @Override
    protected void prePersist() {
        super.prePersist();
        this.fillUpdatedBy();
    }

    @PreUpdate
    protected void preUpdate() {
        this.fillUpdatedBy();
    }

    // 更新監査の識別子を現在の実行主体から取得する。取得に失敗した場合は SYSTEM を設定して保存を続ける。
    private void fillUpdatedBy() {
        // 監査主体の取得を先に試み、認証のない定期処理も一貫した監査名で保存できるようにする。
        try {
            this.updatedBy = SecurityUtil.getAuditorIdentity();
        } catch (NullPointerException e) {
            log.warn("No authentication found; 'updatedBy' will be set to 'SYSTEM'.");
            this.updatedBy = "SYSTEM";
        } catch (Exception e) {
            log.warn("Unable to get current username for updatedBy. Falling back to 'SYSTEM'.", e);
            this.updatedBy = "SYSTEM";
        }
    }
}
