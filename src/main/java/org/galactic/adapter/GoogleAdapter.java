package org.galactic.adapter;

import com.google.api.client.auth.oauth2.Credential;
import com.google.api.client.auth.oauth2.TokenResponse;
import com.google.api.client.extensions.java6.auth.oauth2.AuthorizationCodeInstalledApp;
import com.google.api.client.extensions.jetty.auth.oauth2.LocalServerReceiver;
import com.google.api.client.googleapis.auth.oauth2.GoogleAuthorizationCodeFlow;
import com.google.api.client.googleapis.javanet.GoogleNetHttpTransport;
import com.google.api.client.http.HttpResponseException;
import com.google.api.client.http.HttpTransport;
import com.google.api.client.json.gson.GsonFactory;
import com.google.api.services.gmail.Gmail;
import com.google.api.services.gmail.GmailScopes;
import com.google.api.services.gmail.model.ListMessagesResponse;
import com.google.api.services.gmail.model.Message;
import com.google.auth.http.HttpCredentialsAdapter;
import com.google.auth.oauth2.UserCredentials;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

@Slf4j
@ApplicationScoped
public class GoogleAdapter {

    @ConfigProperty(name = "google.gmail.client-id")
    String clientId;

    @ConfigProperty(name = "google.gmail.client-secret")
    String clientSecret;

    @ConfigProperty(name = "google.gmail.refresh-token")
    String refreshToken;

    @ConfigProperty(name = "job.mail-fetch.maxResult")
    Long maxResult;

    @ConfigProperty(name = "job.mail-fetch.query")
    String query;

    @ConfigProperty(name = "google.redirect.url")
    String redirectUri;

    @ConfigProperty(name = "google.token.store")
    Path tokenStore;

    private Gmail gmail;
    private GoogleAuthorizationCodeFlow flow;

    private volatile boolean tokenExpired = false;

    @PostConstruct
    void init() {
        try {
            var transport = GoogleNetHttpTransport.newTrustedTransport();
            this.flow = new GoogleAuthorizationCodeFlow.Builder(
                    transport, GsonFactory.getDefaultInstance(),
                    clientId, clientSecret,
                    List.of(GmailScopes.GMAIL_READONLY))
                    .setAccessType("offline")
                    .setApprovalPrompt("force")
                    .build();
            getGmail(transport, loadRefreshToken());
        } catch (GeneralSecurityException | IOException e) {
            throw new IllegalStateException("Failed to create Gmail client", e);
        }
    }

    public String authorizationUrl() {
        return flow.newAuthorizationUrl().setRedirectUri(redirectUri).build();
    }

    public synchronized void completeReAuth(String code) throws IOException, GeneralSecurityException {
        TokenResponse tokens = flow.newTokenRequest(code).setRedirectUri(redirectUri).execute();
        String token = tokens.getRefreshToken();
        if (token == null) {
            throw new IOException("Google returned no refresh token");
        }
        persistToken(token);
        getGmail(flow.getTransport(), token);
        this.tokenExpired = false;
        log.info("Gmail re-authorized, refresh token stored");
    }

    private String loadRefreshToken() {
        try {
            if (Files.exists(tokenStore)) {
                Properties p = new Properties();
                try (var in = Files.newInputStream(tokenStore)) { p.load(in); }
                String t = p.getProperty("refresh-token");
                if (t != null && !t.isBlank()) {
                    log.info("Loaded refresh token from token store");
                    return t;
                }
            }
        } catch (IOException e) {
            log.warn("Cannot read token store, falling back to config", e);
        }
        return refreshToken;
    }

    private void persistToken(String token) throws IOException {

        if(!Files.exists(tokenStore.getParent())){
            Files.createDirectories(tokenStore.getParent());
        }
        Properties p = new Properties();
        p.setProperty("refresh-token", token);
        try (var out = Files.newOutputStream(tokenStore)) {
            p.store(out, "gmail oauth tokens");
        }
    }

    private void getGmail(HttpTransport transport, String refreshToken) throws GeneralSecurityException, IOException {
        UserCredentials credentials = UserCredentials.newBuilder()
                .setClientId(clientId)
                .setClientSecret(clientSecret)
                .setRefreshToken(refreshToken)
                .build();

        gmail = new Gmail.Builder(
                transport,
                GsonFactory.getDefaultInstance(),
                new HttpCredentialsAdapter(credentials))
                .build();
    }


    private String renewRefreshToken() {

        try {
            GoogleAuthorizationCodeFlow flow =
                    new  GoogleAuthorizationCodeFlow.Builder(GoogleNetHttpTransport.newTrustedTransport(),
                    GsonFactory.getDefaultInstance(), clientId, clientSecret,
                                    List.of(GmailScopes.GMAIL_READONLY))          // ← you were missing this
                            .setAccessType("offline")                     // ← REQUIRED: asks for refresh_token
                            .setApprovalPrompt("force")                   // ← REQUIRED: refresh_token on every consent, not just first
                            .build();
            LocalServerReceiver receiver = new LocalServerReceiver.Builder()
                    .setHost("localhost")
                    .build();                                     // binds a free port, captures the callback

            Credential credential =
                    new AuthorizationCodeInstalledApp(flow, receiver)
                            .authorize("user");
            return credential.getRefreshToken();
        } catch (GeneralSecurityException | IOException e) {
            throw new RuntimeException(e);
        }

    }

    public List<Message> getMessages() throws IOException, GeneralSecurityException {

        if(tokenExpired) {
            log.warn("Token expired. please renew");
            return new ArrayList<>();
        }
        ListMessagesResponse response;
        try {
             response = this.gmail.users()
                    .messages()
                    .list("me")
                    .setQ(this.query)
                    .setMaxResults(this.maxResult)
                    .execute();
        } catch (HttpResponseException e) {
            log.error("error getMessages: {}", e.getMessage());
            log.error("error getMessages code: {}", e.getStatusCode());
            if(e.getStatusCode() == 400 || e.getStatusCode() == 401) {
                this.tokenExpired = true;
            }
            throw new GeneralSecurityException(e.getStatusMessage());
        }
        return response.getMessages() == null
                ? List.of()
                : response.getMessages();
    }

    public Message getMessage(String messageId) throws IOException, GeneralSecurityException {
        if(this.tokenExpired) {
            log.warn("Token expired. please renew");
            return null;
        }
        try {
            return this.gmail.users()
                    .messages()
                    .get("me", messageId)
                    .setFormat("full")
                    .execute();
        } catch (HttpResponseException e) {
            log.error("error getMessage : {}", e.getMessage());
            log.error("error getMessage code: {}", e.getStatusCode());
            if(e.getStatusCode() == 400) {
                refreshToken = renewRefreshToken();
                return getMessage(messageId);
            }
            throw new GeneralSecurityException(e.getStatusMessage());
        }
    }

    public boolean isAuthExpired() {
        return tokenExpired;
    }
}
