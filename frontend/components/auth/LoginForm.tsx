"use client";

import Link from "next/link";
import { useState } from "react";
import { Alert } from "@/components/ui/Alert";
import { Button } from "@/components/ui/Button";
import { Input } from "@/components/ui/Input";
import { useAuth } from "@/context/AuthContext";
import { ApiError } from "@/lib/api";

export function LoginForm() {
  const { login } = useAuth();
  const [email, setEmail] = useState("");
  const [password, setPassword] = useState("");
  const [error, setError] = useState<string | null>(null);
  const [fields, setFields] = useState<Record<string, string>>({});
  const [isLoading, setIsLoading] = useState(false);

  async function handleSubmit(e: React.FormEvent) {
    e.preventDefault();
    setError(null);
    setFields({});
    const currentForm = e.currentTarget;
    if (new TextEncoder().encode(password).length > 72) {
      setFields({ password: "Password cannot exceed 72 UTF-8 bytes." });
      currentForm.querySelector<HTMLInputElement>("[name=password]")?.focus();
      return;
    }
    setIsLoading(true);
    try {
      await login({ email: email.trim(), password });
    } catch (err) {
      if (err instanceof ApiError) {
        setFields(err.fields);
        const first = Array.from(
          currentForm.querySelectorAll<HTMLElement>("[name]"),
        ).find((control) => err.fields[control.getAttribute("name") ?? ""]);
        first?.focus();
      }
      setError(
        err instanceof Error ? err.message : "Invalid email or password.",
      );
    } finally {
      setIsLoading(false);
    }
  }

  return (
    <form onSubmit={handleSubmit} className="flex flex-col gap-5">
      {error && (
        <Alert
          variant="error"
          message={error}
          onDismiss={() => setError(null)}
        />
      )}

      <Input
        label="Email address"
        name="email"
        error={fields.email}
        maxLength={255}
        type="email"
        autoComplete="email"
        required
        value={email}
        onChange={(e) => {
          setEmail(e.target.value);
          setFields({ ...fields, email: "" });
        }}
        placeholder="you@example.com"
      />

      <Input
        label="Password"
        name="password"
        error={fields.password}
        type="password"
        autoComplete="current-password"
        required
        value={password}
        onChange={(e) => {
          setPassword(e.target.value);
          setFields({ ...fields, password: "" });
        }}
        placeholder="••••••••"
      />

      <Button
        type="submit"
        size="lg"
        isLoading={isLoading}
        className="w-full mt-1"
      >
        Sign In
      </Button>

      <Link
        href="/forgot-password"
        className="text-center text-sm font-medium text-blue-700 underline"
      >
        Forgot your password?
      </Link>
      <p className="text-center text-sm text-slate-600">
        Don&apos;t have an account?{" "}
        <Link
          href="/register"
          className="font-medium text-blue-600 hover:text-blue-700 hover:underline"
        >
          Create one free
        </Link>
      </p>
    </form>
  );
}
