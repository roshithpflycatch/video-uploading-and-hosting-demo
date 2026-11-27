package com.example.videoapi.storage;

import java.util.Optional;

/**
 * Where the BROWSER reaches the platform (scheme://host[:port]). Presigned upload URLs are signed for exactly
 * this origin - SigV4 signs the Host header - so it has to be the address the user really typed, whether that
 * is localhost, a LAN IP or a domain.
 */
public interface PublicOriginProvider {

    /** The origin of the request being handled right now, if there is one and it looks sane. */
    Optional<String> currentOrigin();
}
