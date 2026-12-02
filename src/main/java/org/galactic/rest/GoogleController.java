package org.galactic.rest;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.galactic.adapter.GoogleAdapter;

import java.io.IOException;
import java.net.URI;
import java.security.GeneralSecurityException;
import java.util.Map;

@Slf4j
@Path("/auth/google")
@RequiredArgsConstructor
public class GoogleController {

    private final GoogleAdapter adapter;

    @GET
    public Response start() {
        return Response.seeOther(URI.create(adapter.authorizationUrl())).build();
    }

    @GET
    @Path("/callback")
    public Response callback(@QueryParam("code") String code,
                             @QueryParam("error") String error) {
        if (error != null || code == null) {
            return Response.seeOther(URI.create("/?auth=denied")).build();
        }
        try {
            adapter.completeReAuth(code);
        } catch (IOException | GeneralSecurityException e) {
            log.error("failed : {}", e.getMessage());
            throw new RuntimeException(e);
        }
        return Response.seeOther(URI.create("/")).build();
    }

    @GET
    @Path("/status")
    @Produces(MediaType.APPLICATION_JSON)
    public Response status() {
        return Response.ok(Map.of("authExpired", adapter.isAuthExpired())).build();
    }
}
