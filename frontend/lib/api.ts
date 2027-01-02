import {
  decodeAuth,
  decodeEmpty,
  decodeSavedResource,
  decodeSavedResources,
  decodeSearchResults,
  requestHeaders,
} from "./contracts";
import { searchQuery } from "./search";
import type {
  AuthResponse,
  LoginRequest,
  ResourceSearchParams,
  ResourceSearchResult,
  SavedResourceResponse,
  SaveResourceRequest,
  UpdateNotesRequest,
  UserRegistrationRequest,
} from "./types";
import { websiteUrl } from "./website";

// Browser requests always use the app origin. Next/ingress forwards /api to Spring.

const CSRF_COOKIE_NAME = "XSRF-TOKEN";
const CSRF_HEADER_NAME = "X-XSRF-TOKEN";

let onUnauthorized: (() => void) | null = null;
export function setOnUnauthorized(fn: () => void) {
  onUnauthorized = fn;
  return () => {
    if (onUnauthorized === fn) onUnauthorized = null;
  };
}

const fieldMessages: Record<string, string> = {
  email: "Enter a valid email address of up to 255 characters.",
  password: "Check your password. Use at most 72 UTF-8 bytes.",
  firstName: "Enter a first name of up to 255 characters.",
  lastName: "Enter a last name of up to 255 characters.",
  branchOfService: "Choose a valid branch of service.",
  zipCode: "Enter a five-digit ZIP code.",
  radius: "Choose a whole-number radius between 1 and 100 miles.",
  category: "Choose a valid resource category.",
  keyword: "Use a keyword of up to 100 characters.",
  notes: "Check your notes. Use at most 5000 characters.",
};

export class ApiError extends Error {
  constructor(
    message: string,
    public readonly status: number,
    public readonly fields: Record<string, string> = {},
    public readonly retryAfter?: number,
  ) {
    super(message);
    this.name = "ApiError";
  }
}

export class SessionChangedError extends Error {
  constructor() {
    super("The session changed. Please try again.");
  }
}

let sessionVersion = 0;
export function invalidateSessionRequests(): void {
  sessionVersion += 1;
}

// A delayed logout response must finish before a later login sets its cookie.
let authTransition: Promise<void> = Promise.resolve();
function transition<T>(operation: () => Promise<T>): Promise<T> {
  invalidateSessionRequests();
  const result = authTransition.then(operation);
  const settled = result.finally(invalidateSessionRequests);
  authTransition = settled.then(
    () => undefined,
    () => undefined,
  );
  return settled;
}

type ApiRequestOptions = RequestInit & {
  skipUnauthorizedHandler?: boolean;
};

function isUnsafeMethod(method?: string): boolean {
  const normalized = method?.toUpperCase() ?? "GET";
  return !["GET", "HEAD", "OPTIONS", "TRACE"].includes(normalized);
}

function readCookie(name: string): string | null {
  if (typeof document === "undefined") return null;

  const cookie = document.cookie
    .split("; ")
    .find((entry) => entry.startsWith(`${name}=`));

  if (!cookie) return null;
  return decodeURIComponent(cookie.slice(name.length + 1));
}

async function getCsrfToken(): Promise<string> {
  const response = await fetch("/api/v1/auth/csrf", {
    credentials: "include",
    cache: "no-store",
  });
  if (!response.ok) {
    throw new Error("Unable to initialize request security. Please try again.");
  }

  const token = readCookie(CSRF_COOKIE_NAME);
  if (!token) {
    throw new Error(
      "Request security cookie is unavailable. Please allow cookies and try again.",
    );
  }
  return token;
}

async function request<T>(
  path: string,
  decode: (value: unknown) => T,
  options: ApiRequestOptions = {},
): Promise<T> {
  const { skipUnauthorizedHandler = false, ...fetchOptions } = options;

  const version = sessionVersion;
  const headers = requestHeaders(fetchOptions.headers);

  if (isUnsafeMethod(fetchOptions.method)) {
    headers.set(CSRF_HEADER_NAME, await getCsrfToken());
  }

  if (!skipUnauthorizedHandler && version !== sessionVersion)
    throw new SessionChangedError();

  const res = await fetch(path, {
    ...fetchOptions,
    credentials: "include",
    headers,
  });

  if (!skipUnauthorizedHandler && version !== sessionVersion)
    throw new SessionChangedError();

  if (!skipUnauthorizedHandler && res.status === 401) {
    onUnauthorized?.();
  }

  if (!res.ok) {
    const fields: Record<string, string> = {};
    if (res.status === 400) {
      try {
        const body: unknown = await res.json();
        if (
          body &&
          typeof body === "object" &&
          "errors" in body &&
          body.errors &&
          typeof body.errors === "object" &&
          !Array.isArray(body.errors)
        ) {
          for (const [name, detail] of Object.entries(body.errors)) {
            if (
              Object.hasOwn(fieldMessages, name) &&
              typeof detail === "string" &&
              detail.length > 0
            )
              fields[name] = fieldMessages[name];
          }
        }
      } catch {
        // Never display arbitrary response text, including proxy errors.
      }
    }
    const delay = res.headers.get("Retry-After");
    const retryAfter =
      delay && /^[1-9][0-9]{0,5}$/.test(delay) ? Number(delay) : undefined;
    const messages: Record<number, string> = {
      400: "Check your entries and try again.",
      401:
        path === "/api/v1/auth/login"
          ? "Invalid email or password"
          : "Authentication required",
      403: "Access denied",
      404: "Resource not found.",
      409:
        path === "/api/v1/auth/register"
          ? "Unable to complete registration. Check your details or sign in."
          : "Resource already saved.",
      413: "Request too large. Shorten your entries.",
      414: "Shorten your search and try again.",
      429: retryAfter
        ? `Too many requests. Try again in ${retryAfter} seconds.`
        : "Too many requests. Please try again later.",
    };
    throw new ApiError(
      messages[res.status] ?? "Unable to complete request. Please try again.",
      res.status,
      fields,
      retryAfter,
    );
  }

  if (res.status === 204 || res.status === 202) {
    return decode(undefined);
  }

  let value: unknown;
  try {
    value = await res.json();
  } catch {
    throw new Error(
      "The server returned an unexpected response. Please try again.",
    );
  }
  if (!skipUnauthorizedHandler && version !== sessionVersion)
    throw new SessionChangedError();
  return decode(value);
}

export const authApi = {
  requestLink(email: string, reset: boolean): Promise<void> {
    return request(
      reset
        ? "/api/v1/auth/forgot-password"
        : "/api/v1/auth/registration-email",
      decodeEmpty,
      {
        method: "POST",
        body: JSON.stringify({ email }),
        skipUnauthorizedHandler: true,
        referrerPolicy: "no-referrer",
      },
    );
  },
  verify(token: string): Promise<string> {
    return request(
      "/api/v1/auth/verify-email",
      (value) => {
        if (
          value &&
          typeof value === "object" &&
          "email" in value &&
          typeof value.email === "string" &&
          value.email.length <= 255 &&
          value.email.includes("@")
        )
          return value.email;
        throw new Error("Unexpected verification response.");
      },
      {
        method: "POST",
        body: JSON.stringify({ token }),
        skipUnauthorizedHandler: true,
        referrerPolicy: "no-referrer",
        cache: "no-store",
      },
    );
  },
  reset(token: string, password: string): Promise<void> {
    return request("/api/v1/auth/reset-password", decodeEmpty, {
      method: "POST",
      body: JSON.stringify({ token, password }),
      skipUnauthorizedHandler: true,
      referrerPolicy: "no-referrer",
      cache: "no-store",
    });
  },
  register(data: UserRegistrationRequest): Promise<AuthResponse> {
    return transition(() =>
      request("/api/v1/auth/register", decodeAuth, {
        referrerPolicy: "no-referrer",
        method: "POST",
        body: JSON.stringify(data),
        skipUnauthorizedHandler: true,
      }),
    );
  },

  login(data: LoginRequest): Promise<AuthResponse> {
    return transition(() =>
      request("/api/v1/auth/login", decodeAuth, {
        method: "POST",
        body: JSON.stringify(data),
        skipUnauthorizedHandler: true,
      }),
    );
  },

  logout(): Promise<void> {
    return transition(() =>
      request("/api/v1/auth/logout", decodeEmpty, {
        method: "POST",
        skipUnauthorizedHandler: true,
      }),
    );
  },

  me(): Promise<AuthResponse> {
    return request("/api/v1/auth/me", decodeAuth, {
      skipUnauthorizedHandler: true,
    });
  },
};

export const resourceApi = {
  async search(
    params: ResourceSearchParams,
    signal?: AbortSignal,
  ): Promise<ResourceSearchResult[]> {
    return request(
      `/api/v1/resources/search?${searchQuery(params)}`,
      decodeSearchResults,
      { signal, cache: "no-store", referrerPolicy: "no-referrer" },
    ).catch((error: unknown) => {
      if (signal?.aborted || error instanceof SessionChangedError) throw error;
      const status = error instanceof ApiError ? error.status : 0;
      const message =
        status === 429
          ? "Search is busy. Please wait a minute and try again."
          : status === 400
            ? "Check the ZIP code and search filters, then try again."
            : "Resource search is temporarily unavailable. Please try again later.";
      throw new ApiError(
        message,
        status,
        error instanceof ApiError ? error.fields : {},
        error instanceof ApiError ? error.retryAfter : undefined,
      );
    });
  },

  getSaved(signal?: AbortSignal): Promise<SavedResourceResponse[]> {
    return request("/api/v1/resources/saved", decodeSavedResources, { signal });
  },

  async save(data: SaveResourceRequest): Promise<SavedResourceResponse> {
    if (
      data.sourceApi !== "VA_FACILITIES" ||
      !data.externalId.trim() ||
      !data.name.trim() ||
      data.externalId.length > 255 ||
      data.name.length > 255 ||
      (data.description?.length ?? 0) > 10000 ||
      (data.phone?.length ?? 0) > 20 ||
      (data.address?.length ?? 0) > 255 ||
      (data.city?.length ?? 0) > 100 ||
      (data.website !== null &&
        (data.website.length > 255 || !websiteUrl(data.website))) ||
      (data.state !== null && !/^[A-Z]{2}$/.test(data.state)) ||
      (data.zipCode !== null && !/^[0-9]{5}(-[0-9]{4})?$/.test(data.zipCode)) ||
      (data.notes?.length ?? 0) > 5000
    ) {
      throw new ApiError(
        "This resource contains invalid details and cannot be saved.",
        400,
      );
    }
    return request("/api/v1/resources/saved", decodeSavedResource, {
      method: "POST",
      body: JSON.stringify(data),
    });
  },

  updateNotes(
    id: string,
    data: UpdateNotesRequest,
  ): Promise<SavedResourceResponse> {
    return request(`/api/v1/resources/saved/${id}/notes`, decodeSavedResource, {
      method: "PATCH",
      body: JSON.stringify(data),
    });
  },

  unsave(id: string): Promise<void> {
    return request(`/api/v1/resources/saved/${id}`, decodeEmpty, {
      method: "DELETE",
    });
  },
};
