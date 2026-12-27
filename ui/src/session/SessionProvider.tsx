import { useQuery, useQueryClient } from '@tanstack/react-query';
import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import { configureApi } from '../api/client';
import { authApi, queryKeys } from '../api/endpoints';
import type { CompanyBrief, LoginRequest, Role, UserView } from '../api/types';
import { useNotify } from '../components/Notifier';
import { availableRoles, resolveActiveRole } from './roles';
import { sessionStore } from './storage';

export type SessionStatus = 'anonymous' | 'loading' | 'error' | 'authenticated';

export interface Session {
  status: SessionStatus;
  user?: UserView;
  /** Компания пользователя: в MVP одна (roles.md §10). */
  company?: CompanyBrief;
  roles: Role[];
  /** null — гость: нет компании и ролей оператора. */
  activeRole: Role | null;
  /** Профиль больше не содержит ранее выбранную роль. */
  roleRevoked: boolean;
  /** Ошибка загрузки профиля (сбой связи) — экран показывает «Обновить». */
  profileError: unknown;
  login: (credentials: LoginRequest) => Promise<UserView>;
  logout: (reason?: 'expired') => void;
  setActiveRole: (role: Role) => void;
  reloadProfile: () => void;
}

const SessionContext = createContext<Session | null>(null);

export function SessionProvider({ children }: { children: ReactNode }) {
  const queryClient = useQueryClient();
  const notify = useNotify();
  const [token, setToken] = useState<string | null>(() => sessionStore.getToken());
  const [storedRole, setStoredRole] = useState<Role | null>(() => sessionStore.getActiveRole());
  const logoutRef = useRef<(reason?: 'expired') => void>(() => undefined);

  // Слой запросов читает токен и роль напрямую из хранилища, а о 401 и отозванной роли сообщает сюда.
  // Настраивается сразу при первом рендере: запрос /me после перезагрузки страницы стартует раньше
  // эффектов этого компонента и без настройки ушёл бы без токена (401 и выход из системы).
  useState(() =>
    configureApi({
      getToken: () => sessionStore.getToken(),
      getActiveRole: () => sessionStore.getActiveRole(),
      onUnauthorized: () => logoutRef.current('expired'),
      onAccessDenied: (error) => {
        void queryClient.invalidateQueries({ queryKey: queryKeys.me }).then(() => {
          // После обновления профиля прежний экран и его диалоги могут исчезнуть.
          if (error.code === 'MEMBERSHIP_REVOKED' && sessionStore.getToken()) notify.error(error);
        });
      },
    }),
  );

  const meQuery = useQuery({
    queryKey: queryKeys.me,
    queryFn: authApi.me,
    enabled: token !== null,
    staleTime: 5 * 60_000,
  });

  const user = token ? meQuery.data : undefined;
  const activeRole = resolveActiveRole(user, storedRole);

  const logout = useCallback(
    (reason?: 'expired') => {
      sessionStore.clear();
      if (reason === 'expired') sessionStore.markExpired();
      queryClient.clear();
      setToken(null);
      setStoredRole(null);
    },
    [queryClient],
  );

  useEffect(() => {
    logoutRef.current = logout;
  }, [logout]);

  const login = useCallback(
    async (credentials: LoginRequest) => {
      const response = await authApi.login(credentials);
      sessionStore.setToken(response.accessToken, response.expiresIn);
      const role = resolveActiveRole(response.user, sessionStore.getActiveRole());
      sessionStore.setActiveRole(role);
      queryClient.setQueryData(queryKeys.me, response.user);
      setStoredRole(role);
      setToken(response.accessToken);
      return response.user;
    },
    [queryClient],
  );

  const setActiveRole = useCallback(
    (role: Role | null) => {
      sessionStore.setActiveRole(role);
      setStoredRole(role);
      // Данные другой роли не должны остаться на экране: сбрасываем всё, кроме профиля
      queryClient.removeQueries({ predicate: (query) => query.queryKey[0] !== queryKeys.me[0] });
    },
    [queryClient],
  );

  // При автоматической смене роли сбрасываем те же данные, что и при ручной.
  useEffect(() => {
    if (!user || activeRole === storedRole) return;
    if (storedRole === null) {
      // Первый выбор роли после регистрации не должен отменять запросы нового экрана.
      sessionStore.setActiveRole(activeRole);
      setStoredRole(activeRole);
    } else {
      setActiveRole(activeRole);
    }
  }, [user, activeRole, storedRole, setActiveRole]);

  const reloadProfile = useCallback(() => void meQuery.refetch(), [meQuery]);

  const status: SessionStatus = !token ? 'anonymous' : user ? 'authenticated' : meQuery.isError ? 'error' : 'loading';

  const value = useMemo<Session>(
    () => ({
      status,
      user,
      company: user?.companies?.[0],
      roles: availableRoles(user),
      activeRole: user ? activeRole : null,
      roleRevoked: Boolean(user && storedRole && activeRole !== storedRole),
      profileError: meQuery.error,
      login,
      logout,
      setActiveRole,
      reloadProfile,
    }),
    [status, user, activeRole, storedRole, meQuery.error, login, logout, setActiveRole, reloadProfile],
  );

  return <SessionContext.Provider value={value}>{children}</SessionContext.Provider>;
}

export function useSession(): Session {
  const session = useContext(SessionContext);
  if (!session) throw new Error('useSession вне SessionProvider');
  return session;
}
