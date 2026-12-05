package jp.co.translacat.domain.accountbook.member.service;

import jp.co.translacat.domain.accountbook.accountbook.entity.AccountBook;
import jp.co.translacat.domain.accountbook.accountbook.service.AccountBookAccessService;
import jp.co.translacat.domain.accountbook.lifecycle.AccountBookWriteGuard;
import jp.co.translacat.domain.accountbook.member.dto.AccountBookMemberInviteRequestDto;
import jp.co.translacat.domain.accountbook.member.dto.AccountBookMemberResponseDto;
import jp.co.translacat.domain.accountbook.member.entity.AccountBookMember;
import jp.co.translacat.domain.accountbook.member.repository.AccountBookMemberRepository;
import jp.co.translacat.domain.accountbook.common.account.AccountIdentity;
import jp.co.translacat.domain.accountbook.common.account.AccountDirectory;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class AccountBookMemberService {
    private final AccountBookAccessService accountBookAccessService;
    private final AccountBookMemberRepository accountBookMemberRepository;
    private final AccountDirectory accounts;
    private final AccountBookWriteGuard writeGuard;

    /** 帳簿の閲覧権限を確認してから、現在の会員の公開プロフィールを取得する。 */
    public List<AccountBookMemberResponseDto> getMembers(Long accountBookId, Long userId) {
        accountBookAccessService.getAccessibleAccountBook(accountBookId, userId);

        return accountBookMemberRepository.findByAccountBook_IdAndDeletedFalseOrderByRoleAscIdAsc(accountBookId)
                .stream()
                .map(member -> AccountBookMemberResponseDto.from(
                        member, accounts.getById(member.getUserId())))
                .toList();
    }

    @Transactional
    public AccountBookMemberResponseDto inviteMember(
            Long accountBookId, AccountBookMemberInviteRequestDto request, Long ownerUserId) {
        accountBookAccessService.checkOwnerForAccountLookup(accountBookId, ownerUserId);

        // 権限のないユーザーが公開 ID を検索できないよう、所有者の判定を済ませてから照会する。
        AccountIdentity invitedUser = accounts.findByPublicId(request.publicId());

        if (invitedUser == null) {
            throw new IllegalArgumentException("초대할 사용자를 찾을 수 없습니다.");
        }

        if (invitedUser.id().equals(ownerUserId)) {
            throw new IllegalArgumentException("자기 자신은 초대할 수 없습니다.");
        }

        // 所有者と招待先を昇順で確保し、帳簿をロックした後で権限を再確認する。
        writeGuard.lockWritableAccounts(ownerUserId, invitedUser.id());
        AccountBook accountBook = accountBookAccessService.getOwnerAccountBook(accountBookId, ownerUserId);
        Optional<AccountBookMember> existingMember =
                accountBookMemberRepository.findByAccountBook_IdAndUserId(accountBookId, invitedUser.id());

        if (existingMember.isPresent()) {
            AccountBookMember member = existingMember.get();

            if (!member.isDeleted()) {
                throw new IllegalArgumentException("이미 가계부 멤버입니다.");
            }

            member.restoreAsMember();

            return AccountBookMemberResponseDto.from(member, invitedUser);
        }

        AccountBookMember member = AccountBookMember.createMember(accountBook, invitedUser.id());

        return AccountBookMemberResponseDto.from(accountBookMemberRepository.save(member), invitedUser);
    }

    @Transactional
    public boolean leaveAccountBook(Long accountBookId, Long userId) {
        writeGuard.lockWritableAccounts(userId);
        writeGuard.checkBook(accountBookId);
        AccountBookMember member =
                accountBookMemberRepository.findByAccountBook_IdAndUserIdAndDeletedFalse(accountBookId, userId)
                        .filter(accountBookMember -> !accountBookMember.isOwner())
                        .orElseThrow(() -> new IllegalArgumentException("나갈 수 있는 멤버를 찾을 수 없습니다."));

        member.delete();

        return true;
    }

    @Transactional
    public boolean removeMember(Long accountBookId, Long targetUserId, Long ownerUserId) {
        accountBookAccessService.getOwnerAccountBook(accountBookId, ownerUserId);

        AccountBookMember member =
                accountBookMemberRepository.findByAccountBook_IdAndUserId(accountBookId, targetUserId)
                        .filter(accountBookMember -> !accountBookMember.isOwner())
                        .filter(accountBookMember -> !accountBookMember.isDeleted())
                        .orElseThrow(() -> new IllegalArgumentException("멤버를 찾을 수 없습니다."));

        member.delete();

        return true;
    }
}