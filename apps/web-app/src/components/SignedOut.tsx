export function SignedOut({ loginFailed }: { loginFailed: boolean }) {
  return (
    <section className="card" aria-labelledby="welcome-heading">
      <h2 id="welcome-heading">Welcome</h2>
      <p>Sign in or create an account to open a current account and manage your money.</p>
      {loginFailed && (
        <p role="alert" className="error">
          Sign-in did not complete. Please try again.
        </p>
      )}
      {/* A navigation, not a fetch: the gateway redirects to the identity provider. */}
      <a className="button" href="/auth/login?returnTo=/">
        Sign in
      </a>
    </section>
  )
}
