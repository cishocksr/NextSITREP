import { EmailRequest } from "@/components/auth/AccountAccess";
export const metadata = {
  title: "Forgot your password?",
  referrer: "no-referrer" as const,
};
export default function Page() {
  return (
    <div className="flex min-h-[calc(100vh-4rem)] items-center justify-center px-4 py-12">
      <div className="w-full max-w-md">
        <h1 className="mb-6 text-center text-2xl font-bold text-slate-900">
          Forgot your password?
        </h1>
        <div className="rounded-2xl border border-slate-200 bg-white p-8 shadow-sm">
          <EmailRequest reset />
        </div>
      </div>
    </div>
  );
}
