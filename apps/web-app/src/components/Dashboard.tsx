import type { SessionState } from '../api/client'
import { problemMessage } from '../api/client'
import { useAccounts, useLogout, useProfile } from '../api/hooks'
import { AccountsCard } from './AccountsCard'
import { ActivityCard } from './ActivityCard'
import { NotificationsCard } from './NotificationsCard'
import { ProfileCard } from './ProfileCard'
import { TransfersCard } from './TransfersCard'

export function Dashboard({ session }: { session: SessionState }) {
  const profile = useProfile(true)
  const accounts = useAccounts(true)
  const logout = useLogout()

  return (
    <>
      <div className="toolbar">
        <p>
          Signed in as <strong>{session.user?.name ?? session.user?.email}</strong>
        </p>
        <button type="button" className="secondary" onClick={() => logout.mutate()} disabled={logout.isPending}>
          Sign out
        </button>
      </div>

      {profile.isPending && <p role="status">Loading your profile…</p>}
      {profile.isError && (
        <p role="alert" className="error">
          {problemMessage(profile.error)}
        </p>
      )}
      {profile.data && <ProfileCard customer={profile.data} />}
      {profile.data && <NotificationsCard />}

      {accounts.isError && (
        <p role="alert" className="error">
          {problemMessage(accounts.error)}
        </p>
      )}
      {accounts.data && (
        <>
          <AccountsCard accounts={accounts.data} canOpen={profile.data?.kycStatus === 'APPROVED'} />
          {profile.data?.kycStatus === 'APPROVED' && accounts.data.length > 0 && (
            <TransfersCard accounts={accounts.data} />
          )}
          {accounts.data.length > 0 && <ActivityCard accounts={accounts.data} />}
        </>
      )}
    </>
  )
}
