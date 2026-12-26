import Box from '@mui/material/Box';
import Button from '@mui/material/Button';
import { Link } from 'react-router';
import { useQuery } from '@tanstack/react-query';
import { companiesApi, queryKeys } from '../api/endpoints';
import { CompanyStatusBadge } from '../components/StatusBadge';
import { CompanyMembers } from './CompanyMembers';
import { KeyValueGrid, Muted, Page, PageTitle, Panel, PanelTitle } from '../components/ui/Panel';
import { EmptyState, ErrorState, LoadingState } from '../components/states';
import { formatDate } from '../lib/format';
import { isCompanyRole } from '../session/roles';
import { useSession } from '../session/SessionProvider';
import { texts } from '../texts/ru';

const t = texts.company;

// UI-04. Моя компания (ui-requirements.md §6.4, макет «UI-04 Моя компания»).
export function CompanyPage() {
  const { activeRole, company, roles } = useSession();
  const query = useQuery({
    queryKey: queryKeys.company(company?.id ?? ''),
    queryFn: () => companiesApi.get(company!.id),
    enabled: Boolean(company),
  });

  if (!company) return <EmptyState text={t.noCompany} />;
  if (query.isPending) return <LoadingState />;
  if (query.isError) return <ErrorState error={query.error} onRetry={() => void query.refetch()} />;

  const data = query.data;
  const manages = activeRole === 'CLIENT_OWNER' || activeRole === 'CLIENT_ADMIN';
  const myRoles = roles.filter(isCompanyRole).map((role) => texts.roles[role]);
  const subtitle =
    data.status === 'ACTIVE'
      ? t.confirmed(formatDate(data.confirmedAt))
      : data.status === 'PENDING'
        ? t.pending
        : t.rejected(data.rejectReason ?? '');

  return (
    <Page testId="company-page">
      <Box sx={{ display: 'flex', alignItems: 'center', gap: '12px' }}>
        <PageTitle testId="company-title">{data.name}</PageTitle>
        <CompanyStatusBadge status={data.status} />
      </Box>
      <Muted>{subtitle}</Muted>
      <Panel gap={18}>
        <PanelTitle>{t.requisites}</PanelTitle>
        <KeyValueGrid
          columnGap={40}
          rowGap={18}
          items={[
            { label: t.inn, value: data.inn },
            { label: t.kpp, value: data.kpp || '—' },
            { label: t.ogrn, value: data.ogrn || '—' },
            { label: t.legalAddress, value: data.legalAddress || '—' },
            { label: t.yourRoles, value: myRoles.join(', ') || '—' },
          ]}
        />
      </Panel>
      {data.status === 'REJECTED' && activeRole === 'CLIENT_OWNER' && (
        <Box>
          <Button
            component={Link}
            to="/company/new"
            state={{ resubmit: true }}
            variant="contained"
            data-testid="company-new-resubmit"
          >
            {texts.companyNew.resubmit}
          </Button>
        </Box>
      )}
      {manages &&
        (data.status === 'ACTIVE' ? (
          <CompanyMembers key={data.id + activeRole} companyId={data.id} activeRole={activeRole} />
        ) : (
          <Muted>{t.inactive}</Muted>
        ))}
    </Page>
  );
}
