package jp.co.translacat.domain.accountbook.invitation.service;

import jp.co.translacat.domain.accountbook.accountbook.entity.AccountBook;
import jp.co.translacat.domain.accountbook.accountbook.service.AccountBookAccessService;
import jp.co.translacat.domain.accountbook.invitation.dto.AccountBookInvitationCreateRequestDto;
import jp.co.translacat.domain.accountbook.invitation.dto.AccountBookInvitationResponseDto;
import jp.co.translacat.domain.accountbook.invitation.entity.AccountBookInvitation;
import jp.co.translacat.domain.accountbook.invitation.enums.AccountBookInvitationStatus;
import jp.co.translacat.domain.accountbook.invitation.repository.AccountBookInvitationRepository;
import jp.co.translacat.domain.accountbook.lifecycle.AccountBookWriteGuard;
import jp.co.translacat.domain.accountbook.member.entity.AccountBookMember;
import jp.co.translacat.domain.accountbook.member.enums.AccountBookMemberRole;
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
public class AccountBookInvitationService {
    private final AccountBookAccessService accountBookAccessService;
    private final AccountBookInvitationRepository accountBookInvitationRepository;
    private final AccountBookMemberRepository accountBookMemberRepository;
    private final AccountDirectory accounts;
    private final AccountBookWriteGuard writeGuard;

    @Transactional
    public AccountBookInvitationResponseDto createInvitation(
            Long accountBookId, AccountBookInvitationCreateRequestDto request, Long inviterUserId) {
        accountBookAccessService.checkOwnerForAccountLookup(accountBookId, inviterUserId);

        AccountIdentity inviter = accounts.getById(inviterUserId);

        AccountIdentity invitee = accounts.findByPublicId(request.publicId());

        if (invitee == null) {
            throw new IllegalArgumentException("초대할 사용자를 찾을 수 없습니다.");
        }

        if (invitee.id().equals(inviterUserId)) {
            throw new IllegalArgumentException("자기 자신은 초대할 수 없습니다.");
        }

        // アカウントの削除と新しい招待を直列化し、一覧照会後も所有権が有効かを確認する。
        writeGuard.lockWritableAccounts(inviterUserId, invitee.id());
        AccountBook accountBook = accountBookAccessService.getOwnerAccountBook(accountBookId, inviterUserId);
        boolean alreadyMember = accountBookMemberRepository.existsByAccountBook_IdAndUserIdAndDeletedFalse(
                accountBookId, invitee.id());

        if (alreadyMember) {
            throw new IllegalArgumentException("이미 가계부 멤버입니다.");
        }

        boolean alreadyPending = accountBookInvitationRepository.existsByAccountBook_IdAndInviteeIdAndStatus(
                accountBookId, invitee.id(), AccountBookInvitationStatus.PENDING);

        if (alreadyPending) {
            throw new IllegalArgumentException("이미 대기 중인 초대가 있습니다.");
        }

        AccountBookInvitation invitation =
                AccountBookInvitation.createPending(accountBook, inviter.id(), invitee.id(), AccountBookMemberRole.MEMBER);

        return AccountBookInvitationResponseDto.from(accountBookInvitationRepository.save(invitation), inviter, invitee);
    }

    @Transactional
    public Boolean cancelInvitation(Long accountBookId, Long invitationId, Long ownerUserId) {
        accountBookAccessService.getOwnerAccountBook(accountBookId, ownerUserId);

        AccountBookInvitation invitation =
                accountBookInvitationRepository.findByIdAndAccountBook_Id(invitationId, accountBookId)
                        .orElseThrow(() -> new IllegalArgumentException("초대를 찾을 수 없습니다."));

        invitation.cancel();

        return true;
    }

    public List<AccountBookInvitationResponseDto> getPendingInvitationsByAccountBook(
            Long accountBookId, Long ownerUserId) {
        accountBookAccessService.getOwnerAccountBook(accountBookId, ownerUserId);

        return accountBookInvitationRepository
                .findByAccountBook_IdAndStatusOrderByIdDesc(accountBookId, AccountBookInvitationStatus.PENDING)
                .stream()
                .map(this::toResponse)
                .toList();
    }

    public List<AccountBookInvitationResponseDto> getReceivedPendingInvitations(Long inviteeUserId) {
        writeGuard.checkAccount(inviteeUserId);
        return accountBookInvitationRepository
                .findByInviteeIdAndStatusOrderByIdDesc(inviteeUserId, AccountBookInvitationStatus.PENDING)
                .stream()
                .map(this::toResponse)
                .toList();
    }

    /** 宛先が本人の保留中の招待を、会員行への反映と同時に確定する。 */
    @Transactional
    public AccountBookInvitationResponseDto acceptInvitation(Long invitationId, Long inviteeUserId) {
        AccountBookInvitation invitation = lockPending(invitationId, inviteeUserId, "수락 가능한 초대를 찾을 수 없습니다.");

        Optional<AccountBookMember> existingMember = accountBookMemberRepository.findByAccountBook_IdAndUserId(
                invitation.getAccountBook().getId(), inviteeUserId);

        if (existingMember.isPresent()) {
            AccountBookMember member = existingMember.get();

            if (!member.isDeleted()) {
                throw new IllegalArgumentException("이미 가계부 멤버입니다.");
            }

            member.restoreAsRole(invitation.getRole());
        } else {
            accountBookMemberRepository.save(AccountBookMember.createMember(
                    invitation.getAccountBook(), invitation.getInviteeId(), invitation.getRole()));
        }

        invitation.accept();

        return toResponse(invitation);
    }

    @Transactional
    public AccountBookInvitationResponseDto rejectInvitation(Long invitationId, Long inviteeUserId) {
        AccountBookInvitation invitation = lockPending(invitationId, inviteeUserId, "거절 가능한 초대를 찾을 수 없습니다.");

        invitation.reject();

        return toResponse(invitation);
    }
    // 宛先の削除を止め、帳簿のロック後に保留状態を読み直す。招待者の削除・取消は同じ帳簿をロックする。
    private AccountBookInvitation lockPending(Long invitationId, Long inviteeUserId, String message) {
        writeGuard.lockWritableAccounts(inviteeUserId);
        var observed = accountBookInvitationRepository
                .findByIdAndInviteeIdAndStatus(invitationId, inviteeUserId, AccountBookInvitationStatus.PENDING)
                .orElseThrow(() -> new IllegalArgumentException(message));
        accountBookAccessService.getActiveAccountBook(observed.getAccountBook().getId());
        return accountBookInvitationRepository
                .findByIdAndInviteeIdAndStatus(invitationId, inviteeUserId, AccountBookInvitationStatus.PENDING)
                .orElseThrow(() -> new IllegalArgumentException(message));
    }

    // 既存の ID を維持し、レスポンスの表示情報だけを Core から取得する。
    private AccountBookInvitationResponseDto toResponse(AccountBookInvitation invitation) {
        return AccountBookInvitationResponseDto.from(
                invitation, accounts.getById(invitation.getInviterId()),
                accounts.getById(invitation.getInviteeId()));
    }
}