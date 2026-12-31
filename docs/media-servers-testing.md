# Media servers: device testing

The unit tests cover the flow's decisions against fakes and MockWebServer. What they cannot cover is a
real Jellyfin / AudiobookShelf answering, a real browser running the SSO leg, and a reverse proxy in
front of either — so each connection-flow change also gets a pass on a real server before it ships.

## What you need

- A Jellyfin server (default port `8096`) with **Quick Connect enabled** (Dashboard → General →
  Quick Connect). The app polls `/QuickConnect/Connect` every 5 s for up to 200 polls, so approving the
  code from another signed-in Jellyfin client within that window completes the sign-in.
- An AudiobookShelf server (default port `13378`) with an **OpenID provider** configured
  (Settings → Authentication → OpenID Connect). Any OIDC IdP works; a passkey-capable one (e.g. Pocket
  ID) exercises the same Auth Tab path a user with hardware keys will hit. The redirect URI ABS
  registers for the mobile flow is `audiobookshelf://oauth`; the app never changes it.
- A phone with **Chrome 137+** (or any Custom Tabs provider that declares Auth Tab support) for SSO.
  Without one the SSO button must NOT appear — that is the expected behavior, not a bug. Quick Connect
  and password sign-in have no browser requirement.
- Optionally a reverse proxy that requires custom headers (e.g. a Cloudflare Access-style gate keyed
  on `CF-Access-Client-Id` / `CF-Access-Client-Secret`) to exercise the headers editor end to end.

Point a `devDebug` build at the servers over plain http on the LAN, or over https through a tunnel /
proxy. Only https unlocks SSO; over http the method screen must show password only (an SSO-only server
over http is blocked with the "requires https" error).

## The pass

Run each on a fresh install (no saved servers), then again with the server already saved.

**Address screen**
1. Typing a full URL into the host field (`http://host:8096/jf`) splits it into scheme / host+path /
   port; typing plain text stays verbatim (no auto-brackets, no trailing-slash edits).
2. An IPv6 literal is bracketed in the assembled URL shown under the fields; a hostname is not.
3. A header row with an empty value, an `Authorization` key, or a non-ASCII name is struck through once
   the row loses focus; a duplicate key strikes the earlier row. The struck rows are not sent.

**Connect + routing**
4. Jellyfin with Quick Connect on → method screen (Password + Quick Connect). Off → password screen.
5. ABS with OIDC on, over https, capable browser → method screen with the server's own button text.
   Same server over http → password screen only. Same server on a phone without Auth Tab → password only.
6. A wrong port / unreachable host → a network error on the address screen; the fields keep their values.

**Sign-in paths**
7. Password: wrong credentials → "unauthorized" error, stays on the password screen. Right ones → the
   sheet closes and the server appears in the list with its real name.
8. Quick Connect: the code sheet shows a 6-character code; tapping it copies; approving from another
   client signs in; Cancel stops polling; letting it time out shows the timeout error.
9. SSO: the Auth Tab opens on the IdP (not on the ABS page); completing the login returns to the app and
   signs in; the system back gesture inside the tab cancels silently (no error). Adding a second ABS
   account on the same IdP starts a fresh (ephemeral) session rather than reusing the first login.

**Saved servers**
10. Connection Details from the list and from inside a library show name, URL, username, and every
    custom header; tapping the name renames the connection (persisted, shown in the library title, and on the
    account's other devices after their next sync).
11. Log out from either place deletes the connection; from inside a library it also leaves the library.
12. Revoke the token server-side, then open the library → the "sign in again" alert; Sign In checks the
    saved address by itself and lands on the password (or the method screen); signing in resumes the
    library with the same selected library. With the server stopped it stays on the address, with the error.
13. Stop the server, then open the library → the error alert with Retry / Cancel (no Connection Details:
    a saved connection is rename-only, so the sheet has nothing that fixes a load failure); start it
    again and Retry loads. With items already showing, a failed next page is an alert with OK.

**AudiobookShelf sessions** (2.26.0 and later; 3.0.0 has nothing else)

Start ABS with a short token life (`ACCESS_TOKEN_EXPIRY=360`, in seconds: over the 5 minutes the app renews
ahead by) so an hour's wait takes minutes. Ending a session server-side only stops the next renewal: the access token
works until it expires, so wait that long before expecting the alert (steps 12 and 17).

14. Sign in to a 3.0.0 server with a password, then with SSO; browse, stream and download.
15. Stream a book past the token's life: playing with the screen locked, after a pause longer than it, and
    after a skip to a part not loaded yet. It never stops, and the progress reaches ABS.
16. While it streams, stop the server for 30 seconds: it goes on by itself once the server is back. Stop it for longer
    than what's loaded: the book stops with an error, and Play goes on from there once the server is back.
17. End the session server-side, then play the book → the alert's Sign In lands on the password and, signed
    in, the book plays. With no cloud copy, and with one.
18. Queue several downloads, wait past the token's life: the later ones still download.
19. Sign in to a 2.x server, update it to 3.0.0: the app keeps working without a password. Signed in with an app from
    before sessions: nothing is said at launch, and playing the book asks to sign in, once.

**A book whose server isn't on this phone** (added on another one; or remove the server here)

20. On PRO and on LITE, play an ABS book → "Server not connected", with the address. Connect goes to the sign-in by
    itself, and signed in, the book plays. Not with the server's library opening over it.
21. The same with an address that doesn't answer: the address screen, filled in, with the error. Correct it and sign in:
    the book plays, and playing it later doesn't ask again.
    An ABS book found that way is asked for on every ABS server signed in to: with a second one that doesn't have it, it
    plays all the same, downloads, and its progress reaches its own server.
22. A Jellyfin book: Connect opens the empty form, and signed in, the book plays. With the server on the account (below),
    only the password is left.

**The account's servers** (two devices on one BookPlayer account with a subscription, A and B)

23. Sign in to a server on A with a custom header, then open B → Media Servers lists it with Sign In. It opens on the
    address with the header's name and no value; filled in, Connect and the password sign in.
24. Remove a server on A: it asks first, and says it goes from all devices. Open B → it's gone there too, signed in or
    not, and its streamed book asks to connect it. Closing and opening either app doesn't bring it back.
25. The same with B in airplane mode, back online later. Then add it again on A: B lists it with Sign In.
26. Signed out of BookPlayer, or without a subscription, removing one says nothing of other devices, and they keep it.
27. Install 1.5.0 on B with a server signed in, remove that server on A, then update B: it goes from B, and stays away
    on A.
28. A server that moved: A and B signed in at its address, log out on A and add it at another one, in either order. Open
    B → the old address is gone, and the new one is listed with Sign In.
29. Add a server's second address on A and keep the first: B lists it beside the one it has. Removing one of them on A
    takes it off B, and the other stays on both. Two Jellyfin rows of the same name show their addresses, and so does the
    question before removing one.

**A Jellyfin server's two addresses** (the LAN one and a tunnel's, say)

30. Signed in at one, add the other: the method screen has "Continue as <you>" first, then Quick Connect (when it's on) and
    the password. Continue signs in without a password, both libraries open, and Dashboard → Devices lists this phone once.
31. On B, signed in at one, tap Sign In on the other: it goes straight in. With B signed in as another user, it asks for
    the password.
32. Revoke the token server-side, open one address and sign in with the password. Then open the other: it opens, with no
    alert.
33. Remove one: the other still opens. Remove that one too: the phone is gone from Dashboard → Devices.
34. A copy of the server on another port, made before signing in: adding it asks for the password.
35. AudiobookShelf at two addresses: each asks for its own sign-in.
36. With the LAN address saved first, stream a book at home, then turn the Wi-Fi off. Once it stops, Play goes on from the
    outside address, another book plays from there too, and the progress reaches Jellyfin. Back home, the next play is from
    the LAN.
37. Queue several downloads at home and turn the Wi-Fi off during the first: it goes on from where it was, and the others
    follow.
38. Stop the server: Play says so as with one address. Listen to a downloaded book of it meanwhile: its progress reaches
    Jellyfin once the server is back.
39. Remove one of the two: the question doesn't say its books stop playing. For the last one it does.
