import { problemMessage } from '../api/client'
import { useNotificationStream, useNotifications } from '../api/hooks'

const time = new Intl.DateTimeFormat(undefined, { dateStyle: 'medium', timeStyle: 'short' })

/** Latest messages about the identity check and transfers (also sent by e-mail). */
export function NotificationsCard() {
  const live = useNotificationStream(true)
  const notifications = useNotifications(true, live)

  return (
    <section className="card" aria-labelledby="notifications-heading">
      <h2 id="notifications-heading">Notifications</h2>
      {notifications.isPending && <p role="status">Loading notifications…</p>}
      {notifications.isError && (
        <p role="alert" className="error">
          {problemMessage(notifications.error)}
        </p>
      )}
      {notifications.data?.length === 0 && <p>Nothing new. Messages about your transfers appear here.</p>}
      {notifications.data && notifications.data.length > 0 && (
        <ul className="notifications" aria-label="Latest notifications">
          {notifications.data.map((n) => (
            <li key={n.notificationId}>
              <strong>{n.title}</strong> <span>{n.body}</span>{' '}
              <time dateTime={n.createdAt}>{time.format(new Date(n.createdAt))}</time>
            </li>
          ))}
        </ul>
      )}
    </section>
  )
}
