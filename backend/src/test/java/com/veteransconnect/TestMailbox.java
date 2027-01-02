package com.veteransconnect;

import com.veteransconnect.security.AccountLinks;
import com.veteransconnect.security.AccountMail;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

@Component
@Profile("test")
public class TestMailbox implements AccountMail {
    private record Message(String email, AccountLinks.Purpose purpose, String fragment) {
        @Override public String toString() { return "Message[redacted]"; }
    }
    private final ArrayBlockingQueue<Message> messages = new ArrayBlockingQueue<>(32);
    public void deliver(String email, AccountLinks.Purpose purpose, String fragment) {
        messages.add(new Message(email, purpose, fragment));
    }
    public String take(String email, AccountLinks.Purpose purpose) throws InterruptedException {
        Message message = messages.poll(5, TimeUnit.SECONDS);
        if (message == null || message.purpose != purpose || !message.email.equals(email))
            throw new AssertionError("Missing or unexpected account mail");
        return message.fragment;
    }
}
