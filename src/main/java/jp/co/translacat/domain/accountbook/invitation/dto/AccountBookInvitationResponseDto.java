package jp.co.translacat.domain.accountbook.invitation.dto;

import jp.co.translacat.domain.accountbook.common.account.AccountIdentity;
import jp.co.translacat.domain.accountbook.invitation.entity.AccountBookInvitation;
import jp.co.translacat.domain.accountbook.invitation.enums.AccountBookInvitationStatus;
import jp.co.translacat.domain.accountbook.member.enums.AccountBookMemberRole;

public record AccountBookInvitationResponseDto(Long id, Long accountBookId, String accountBookName, Long inviterUserId,
        String inviterPublicId, String inviterUsername, Long inviteeUserId, String inviteePublicId,
        String inviteeUsername, AccountBookMemberRole role, AccountBookInvitationStatus status) {
    public static AccountBookInvitationResponseDto from(AccountBookInvitation invitation, AccountIdentity inviter, AccountIdentity invitee) {
        return new AccountBookInvitationResponseDto(invitation.getId(), invitation.getAccountBook().getId(),
                invitation.getAccountBook().getName(), invitation.getInviterId(),
                inviter.publicId(), inviter.username(),
                invitation.getInviteeId(), invitee.publicId(),
                invitee.username(), invitation.getRole(), invitation.getStatus());
    }
}