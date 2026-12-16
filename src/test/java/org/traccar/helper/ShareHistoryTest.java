package org.traccar.helper;

import org.junit.jupiter.api.Test;
import org.traccar.model.Action;
import org.traccar.model.User;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

public class ShareHistoryTest {

    private static final long HOUR = 3600000L;

    private final Date now = new Date();

    private Date at(int hours) {
        return new Date(now.getTime() + hours * HOUR);
    }

    private Action action(String type, int hours, long shareId, Date expiration) {
        Action action = new Action();
        action.setActionType(type);
        action.setActionTime(at(hours));
        if (shareId > 0) {
            action.set("shareId", shareId);
        }
        if (expiration != null) {
            action.set("expiration", new SimpleDateFormat(LogAction.SHARE_DATE_FORMAT).format(expiration));
        }
        return action;
    }

    private User share(long id, Date expiration) {
        User user = new User();
        user.setId(id);
        user.setExpirationTime(expiration);
        return user;
    }

    @Test
    public void testSeveralLinks() {
        Action email = action("shareEmail", -4, 11, null);
        email.set("emails", "a@example.com,b@example.com");
        var result = ShareHistory.build(List.of(
                action("share", -5, 11, at(5)),
                email,
                action("share", -3, 12, at(5)),
                action("unshare", -2, 12, at(5)),
                action("share", -9, 10, at(-6)),
                action("share", -1, 13, at(5))), List.of(share(11, at(5)), share(13, at(5))), now);

        assertEquals(List.of(13L, 12L, 11L, 10L), result.stream().map(ShareHistory.Entry::getShareId).toList());
        assertEquals(List.of("active", "removed", "active", "expired"),
                result.stream().map(ShareHistory.Entry::getStatus).toList());
        assertEquals(List.of("a@example.com", "b@example.com"), result.get(2).getEmails());
        assertEquals(at(-2), result.get(1).getRemoved());
        assertNull(result.get(3).getRemoved());
    }

    @Test
    public void testLinksFromBeforeShareId() {
        var result = ShareHistory.build(List.of(
                action("share", -50, 0, at(90)),
                action("unshare", -40, 0, at(90)),
                action("share", -30, 0, at(90))), List.of(share(7, at(90))), now);

        assertEquals(List.of("active", "removed"), result.stream().map(ShareHistory.Entry::getStatus).toList());
        assertEquals(7, result.get(0).getShareId());
    }

    @Test
    public void testActiveLinkWithoutRecordIsListed() {
        var result = ShareHistory.build(List.of(), List.of(share(7, at(1)), share(8, at(-1))), now);

        assertEquals(1, result.size());
        assertEquals(7, result.get(0).getShareId());
        assertEquals("active", result.get(0).getStatus());
        assertNull(result.get(0).getCreated());
    }

    @Test
    public void testAccountDeletedBeforeExpiration() {
        var result = ShareHistory.build(List.of(action("share", -1, 9, at(5))), List.of(), now);

        assertEquals("removed", result.get(0).getStatus());
    }

}
