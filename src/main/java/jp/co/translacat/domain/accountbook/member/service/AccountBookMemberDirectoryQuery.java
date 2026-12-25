package jp.co.translacat.domain.accountbook.member.service;

import jp.co.translacat.domain.accountbook.accountbook.service.AccountBookAccessService;
import jp.co.translacat.domain.accountbook.member.enums.AccountBookMemberRole;
import jp.co.translacat.domain.accountbook.member.repository.AccountBookMemberRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/** 帳簿の会員を照合し、外部照会に使う項目を読み取りトランザクション内で確定する。 */
@Service
@RequiredArgsConstructor
class AccountBookMemberDirectoryQuery {
    private final AccountBookAccessService access;
    private final AccountBookMemberRepository members;

    /** 閲覧権限がある帳簿の有効な会員だけを既存の表示順で返す。 */
    @Transactional(readOnly = true)
    public List<Member> load(Long bookId, Long userId) {
        access.getAccessibleAccountBook(bookId, userId);
        return members.findByAccountBook_IdAndDeletedFalseOrderByRoleAscIdAsc(bookId).stream()
                .map(member -> new Member(member.getId(), member.getUserId(), member.getRole()))
                .toList();
    }

    record Member(Long id, Long userId, AccountBookMemberRole role) {}
}
