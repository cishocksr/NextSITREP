"use client";

import Link from "next/link";
import { useId, useState } from "react";
import { Alert } from "@/components/ui/Alert";
import { Button } from "@/components/ui/Button";
import { Input } from "@/components/ui/Input";
import { Select } from "@/components/ui/Select";
import { useAuth } from "@/context/AuthContext";
import { ApiError } from "@/lib/api";
import type { BranchOfService } from "@/lib/types";
import { BRANCH_LABELS } from "@/lib/types";

const branchOptions = (Object.keys(BRANCH_LABELS) as BranchOfService[]).map(
  (key) => ({
    value: key,
    label: BRANCH_LABELS[key],
  }),
);

export function RegisterForm({
  email,
  token,
}: {
  email: string;
  token: string;
}) {
  const { register } = useAuth();
  const legalErrorId = useId();
  const [error, setError] = useState<string | null>(null);
  const [fieldError, setFieldError] = useState<{
    field: string;
    message: string;
  } | null>(null);
  const [fields, setFields] = useState<Record<string, string>>({});
  const [isLoading, setIsLoading] = useState(false);

  const [form, setForm] = useState({
    firstName: "",
    lastName: "",
    email,
    branchOfService: "" as BranchOfService | "",
    zipCode: "",
    password: "",
    confirmPassword: "",
    acceptsLegal: false,
  });

  function update<K extends keyof typeof form>(
    field: K,
    value: (typeof form)[K],
  ) {
    if (fieldError?.field === field) setFieldError(null);
    setFields({ ...fields, [field]: "" });
    setForm((prev) => ({ ...prev, [field]: value }));
  }

  async function handleSubmit(e: React.FormEvent<HTMLFormElement>) {
    e.preventDefault();
    setError(null);
    setFields({});
    const currentForm = e.currentTarget;
    setFieldError(null);
    const formElement = e.currentTarget;
    function invalid(field: string, message: string) {
      setFieldError({ field, message });
      formElement.querySelector<HTMLElement>(`[name="${field}"]`)?.focus();
    }

    if (!form.branchOfService) {
      invalid("branchOfService", "Please select your branch of service.");
      return;
    }
    if (form.password !== form.confirmPassword) {
      invalid("confirmPassword", "Passwords do not match.");
      return;
    }
    if (form.password.length < 8) {
      invalid("password", "Password must be at least 8 characters.");
      return;
    }
    if (
      new TextEncoder().encode(form.password).length > 72 ||
      !/\S/.test(form.password)
    ) {
      invalid("password", "Use a nonblank password of at most 72 UTF-8 bytes.");
      return;
    }
    if (!form.acceptsLegal) {
      invalid(
        "acceptsLegal",
        "Please agree to the Terms and Privacy Policy to continue.",
      );
      return;
    }

    setIsLoading(true);
    try {
      await register({
        token,
        firstName: form.firstName,
        lastName: form.lastName,
        email: form.email.trim(),
        branchOfService: form.branchOfService,
        zipCode: form.zipCode,
        password: form.password,
      });
    } catch (err) {
      if (err instanceof ApiError) {
        setFields(err.fields);
        const first = Array.from(
          currentForm.querySelectorAll<HTMLElement>("[name]"),
        ).find((control) => err.fields[control.getAttribute("name") ?? ""]);
        first?.focus();
      }
      if (
        err instanceof ApiError &&
        err.status === 400 &&
        Object.keys(err.fields).length === 0
      ) {
        setError(
          "This link is invalid or expired. Request a new registration email.",
        );
        return;
      }
      setError(
        err instanceof Error
          ? err.message
          : "Registration failed. Please try again.",
      );
    } finally {
      setIsLoading(false);
    }
  }

  return (
    <form onSubmit={handleSubmit} className="flex flex-col gap-4">
      {error && (
        <Alert
          variant="error"
          message={error}
          onDismiss={() => setError(null)}
        />
      )}

      {error && (
        <Link href="/register" className="underline">
          Request another link
        </Link>
      )}
      <div className="grid gap-4 sm:grid-cols-2">
        <Input
          label="First name"
          name="firstName"
          error={fields.firstName}
          maxLength={255}
          autoComplete="given-name"
          required
          value={form.firstName}
          onChange={(e) => update("firstName", e.target.value)}
          placeholder="John"
        />
        <Input
          label="Last name"
          name="lastName"
          error={fields.lastName}
          maxLength={255}
          autoComplete="family-name"
          required
          value={form.lastName}
          onChange={(e) => update("lastName", e.target.value)}
          placeholder="Smith"
        />
      </div>

      <Input
        label="Email address"
        name="email"
        error={fields.email}
        maxLength={255}
        type="text"
        autoComplete="email"
        required
        value={form.email}
        readOnly
        placeholder="you@example.com"
      />

      <div className="grid gap-4 sm:grid-cols-2">
        <Select
          label="Branch of service"
          name="branchOfService"
          error={
            fieldError?.field === "branchOfService"
              ? fieldError.message
              : fields.branchOfService
          }
          required
          options={branchOptions}
          placeholder="Select branch"
          value={form.branchOfService}
          onChange={(e) =>
            update("branchOfService", e.target.value as BranchOfService | "")
          }
        />
        <Input
          label="Zip code"
          name="zipCode"
          error={fields.zipCode}
          required
          maxLength={5}
          pattern="[0-9]{5}"
          value={form.zipCode}
          onChange={(e) => update("zipCode", e.target.value)}
          placeholder="90210"
          hint="Used for nearby searches"
        />
      </div>

      <Input
        label="Password"
        name="password"
        error={
          fieldError?.field === "password"
            ? fieldError.message
            : fields.password
        }
        type="password"
        autoComplete="new-password"
        required
        minLength={8}
        value={form.password}
        onChange={(e) => update("password", e.target.value)}
        placeholder="Min. 8 characters"
      />

      <Input
        label="Confirm password"
        name="confirmPassword"
        error={
          fieldError?.field === "confirmPassword"
            ? fieldError.message
            : undefined
        }
        type="password"
        autoComplete="new-password"
        required
        value={form.confirmPassword}
        onChange={(e) => update("confirmPassword", e.target.value)}
        placeholder="Re-enter your password"
      />

      <label className="flex items-start gap-3 rounded-lg border border-slate-200 bg-slate-50 p-3 text-sm text-slate-600">
        <input
          type="checkbox"
          name="acceptsLegal"
          aria-invalid={fieldError?.field === "acceptsLegal" || undefined}
          aria-describedby={
            fieldError?.field === "acceptsLegal" ? legalErrorId : undefined
          }
          required
          checked={form.acceptsLegal}
          onChange={(e) => update("acceptsLegal", e.target.checked)}
          className="mt-1 h-4 w-4 rounded border-slate-300 text-blue-600 focus:ring-blue-500"
        />
        <span className="leading-6">
          I agree to the{" "}
          <Link
            href="/terms"
            className="font-medium text-blue-600 hover:text-blue-700 hover:underline"
          >
            Terms
          </Link>
          ,{" "}
          <Link
            href="/privacy"
            className="font-medium text-blue-600 hover:text-blue-700 hover:underline"
          >
            Privacy Policy
          </Link>
          , and{" "}
          <Link
            href="/disclaimer"
            className="font-medium text-blue-600 hover:text-blue-700 hover:underline"
          >
            Disclaimer
          </Link>
          .
        </span>
      </label>
      {fieldError?.field === "acceptsLegal" && (
        <p id={legalErrorId} className="text-xs text-red-700">
          {fieldError.message}
        </p>
      )}

      <Button
        type="submit"
        size="lg"
        isLoading={isLoading}
        className="w-full mt-1"
      >
        Create Account
      </Button>

      <p className="text-center text-sm text-slate-600">
        Already have an account?{" "}
        <Link
          href="/login"
          className="font-medium text-blue-600 hover:text-blue-700 hover:underline"
        >
          Sign in
        </Link>
      </p>
    </form>
  );
}
