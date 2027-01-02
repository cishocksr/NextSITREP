"use client";

import Link from "next/link";
import { useEffect, useRef, useState } from "react";
import { Alert } from "@/components/ui/Alert";
import { Button } from "@/components/ui/Button";
import { Input } from "@/components/ui/Input";
import { useAuth } from "@/context/AuthContext";
import { ApiError, authApi } from "@/lib/api";
import { notifySessionChange } from "@/lib/auth";
import { RegisterForm } from "./RegisterForm";

const linkStyle = "font-medium text-blue-700 underline";
function safeFailure(error: unknown) {
  return error instanceof ApiError && error.status === 429
    ? error.message
    : "We couldn't complete this request. Please try again later.";
}

export function EmailRequest({ reset }: { reset: boolean }) {
  const [email, setEmail] = useState("");
  const [sent, setSent] = useState(false);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState("");
  const [field, setField] = useState("");
  if (sent)
    return (
      <div className="space-y-4">
        <output className="block">
          If this address is eligible, you’ll receive an email with the next
          steps. Check your spam folder, too.
        </output>
        <Link className={linkStyle} href="/login">
          Return to sign in
        </Link>
      </div>
    );
  return (
    <form
      className="flex flex-col gap-5"
      onSubmit={async (e) => {
        e.preventDefault();
        if (pending) return;
        setPending(true);
        setError("");
        setField("");
        try {
          await authApi.requestLink(email.trim(), reset);
          setSent(true);
        } catch (err) {
          if (err instanceof ApiError && err.fields.email)
            setField(err.fields.email);
          else setError(safeFailure(err));
        } finally {
          setPending(false);
        }
      }}
    >
      <p>
        {reset
          ? "Enter the email you use to sign in."
          : "Verify your email before choosing a password and completing your profile."}
      </p>
      {error && <Alert variant="error" message={error} />}
      <Input
        label="Email address"
        type="email"
        autoComplete="email"
        required
        maxLength={255}
        error={field}
        value={email}
        onChange={(e) => {
          setEmail(e.target.value);
          setField("");
        }}
      />
      <Button type="submit" isLoading={pending}>
        {reset ? "Send reset link" : "Send verification link"}
      </Button>
      <Link href="/login" className={linkStyle}>
        Return to sign in
      </Link>
    </form>
  );
}

export function LinkAction({ reset }: { reset: boolean }) {
  const initialized = useRef(false);
  const [token, setToken] = useState<string | null>(null);
  const [email, setEmail] = useState("");
  const [password, setPassword] = useState("");
  const [confirmation, setConfirmation] = useState("");
  const [error, setError] = useState("");
  const [pending, setPending] = useState(false);
  const [done, setDone] = useState(false);
  const { retrySession } = useAuth();
  useEffect(() => {
    if (initialized.current) return;
    initialized.current = true;
    const fragment = window.location.hash.slice(1);
    window.history.replaceState(
      window.history.state,
      "",
      window.location.pathname,
    );
    setToken(/^[A-Za-z0-9_-]{43}$/.test(fragment) ? fragment : "");
  }, []);
  if (done)
    return (
      <div className="space-y-4">
        <output className="block">
          Your password has been changed. Sign in with your new password.
        </output>
        <Link href="/login" className={linkStyle}>
          Sign in
        </Link>
      </div>
    );
  if (token === null) return <output className="block">Opening link…</output>;
  if (!token)
    return (
      <div className="space-y-4">
        <Alert variant="error" message="This link is invalid or expired." />
        <Link
          className={linkStyle}
          href={reset ? "/forgot-password" : "/register"}
        >
          Request a new link
        </Link>
      </div>
    );
  if (email) return <RegisterForm email={email} token={token} />;
  const tooLong = new TextEncoder().encode(password).length > 72;
  const passwordError = tooLong
    ? "Password cannot exceed 72 UTF-8 bytes."
    : password && !/\S/.test(password)
      ? "Enter a nonblank password."
      : undefined;
  const mismatch =
    confirmation && password !== confirmation
      ? "Passwords do not match."
      : undefined;
  return (
    <form
      className="flex flex-col gap-5"
      onSubmit={async (e) => {
        e.preventDefault();
        if (pending || passwordError || mismatch) return;
        setError("");
        setPending(true);
        try {
          if (reset) {
            await authApi.reset(token, password);
            setToken("");
            setPassword("");
            setConfirmation("");
            setDone(true);
            notifySessionChange();
            void retrySession();
          } else setEmail(await authApi.verify(token));
        } catch (err) {
          if (
            err instanceof ApiError &&
            err.status === 400 &&
            !err.fields.password
          )
            setToken("");
          else
            setError(
              (err instanceof ApiError && err.fields.password) ||
                safeFailure(err),
            );
        } finally {
          setPending(false);
        }
      }}
    >
      {error && <Alert variant="error" message={error} />}
      {reset ? (
        <>
          <Input
            label="New password"
            type="password"
            autoComplete="new-password"
            minLength={8}
            required
            value={password}
            error={passwordError}
            hint="At least 8 characters, up to 72 UTF-8 bytes."
            onChange={(e) => setPassword(e.target.value)}
          />
          <Input
            label="Confirm new password"
            type="password"
            autoComplete="new-password"
            required
            value={confirmation}
            error={mismatch}
            onChange={(e) => setConfirmation(e.target.value)}
          />
          <p>Changing your password signs you out on every device.</p>
        </>
      ) : (
        <p>
          Continue to confirm your email and create your own profile. If you
          didn’t request this link, close this page.
        </p>
      )}
      <Button type="submit" isLoading={pending}>
        {reset ? "Change password" : "Continue registration"}
      </Button>
    </form>
  );
}
