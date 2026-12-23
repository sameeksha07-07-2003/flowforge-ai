package com.flowforgeai.auth;

import java.util.Optional;
import java.util.UUID;

import com.flowforgeai.mail.GmailMailSender;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PasswordRecoveryGmailTest {
    @Test
    void forgotPasswordUsesConfiguredGmailForAnyEligibleEmail() {
        var properties = new AuthProperties("http://localhost:5173", false, "test", "", "",
                "", "", "", "", "gmail");
        var accounts = mock(Accounts.class);
        var auth = mock(AuthService.class);
        var gmail = mock(GmailMailSender.class);
        var limits = mock(RequestLimits.class);
        var account = new Accounts.Account(UUID.randomUUID(), "Yahoo User", "recipient@yahoo.com", "stored-hash", null);
        when(accounts.byEmail(account.email())).thenReturn(Optional.of(account));
        when(accounts.byEmail("unknown@outlook.com")).thenReturn(Optional.empty());
        when(accounts.byEmail("google-only@gmail.com")).thenReturn(Optional.of(
                new Accounts.Account(UUID.randomUUID(), "Google User", "google-only@gmail.com", null, "google-subject")));
        when(auth.issueReset(account)).thenReturn("test-reset-token");
        when(gmail.configured()).thenReturn(true);
        when(gmail.send(anyString(), anyString(), anyString())).thenReturn(new GmailMailSender.Delivery(200, "receipt", null));
        var recovery = new PasswordRecovery(Runnable::run, accounts, auth, properties, RestClient.builder(), gmail, limits);
        var controller = new AuthController(auth, properties, limits, recovery, mock(GoogleAccess.class));

        assertThat(controller.options().passwordResetEnabled()).isTrue();
        assertThat(controller.forgotPassword(new AuthController.ForgotPassword("Recipient@yahoo.com")).getStatusCode().value())
                .isEqualTo(202);
        verify(gmail).send(eq(account.email()), eq("Reset your FlowForge AI password"),
                contains("http://localhost:5173/reset-password#token=test-reset-token"));
        verify(limits).reservePasswordRecoveryEmail();
        doThrow(new RequestLimits.EmailLimitExceeded("Recovery limit reached")).when(limits).reservePasswordRecoveryEmail();
        assertThat(controller.forgotPassword(new AuthController.ForgotPassword(account.email())).getStatusCode().value()).isEqualTo(202);
        verify(gmail, times(1)).send(eq(account.email()), anyString(), anyString());
        verify(auth, times(1)).issueReset(account);
        assertThat(controller.forgotPassword(new AuthController.ForgotPassword("unknown@outlook.com")).getStatusCode().value())
                .isEqualTo(202);
        assertThat(controller.forgotPassword(new AuthController.ForgotPassword("google-only@gmail.com")).getStatusCode().value())
                .isEqualTo(202);
        verify(gmail, never()).send(eq("unknown@outlook.com"), anyString(), anyString());
        verify(gmail, never()).send(eq("google-only@gmail.com"), anyString(), anyString());
    }
}
