# TODO: role assignments with validity in midPoint 4.11

Target: midPoint 4.11.2 (ConnId 1.7.2.0). Retested on 2026-12-25 against a SAP test system.

Steps 1 to 4 are implemented and tested. What is still open is marked `[ ]`. How it works for users, including the limits,
is described in `README.md`.

## Goal

Role assignments sync in both directions, including validity dates and several, possibly overlapping,
assignments of the same role. Assignments made directly in SAP survive every write by midPoint.

Central User Administration (CUA) is out of scope.

## Retest results before the changes

| Check | Result |
| --- | --- |
| Unchanged connector (ConnId 1.6), live tests against SAP | 155 of 155 passed |
| Unchanged connector in midPoint 4.11.2, `SapResourceLiveTest` | 11 of 11 passed, after two rig fixes (see below) |
| Built with ConnId 1.7.2.0, unit tests on JDK 21 and 25 | 107 of 107 passed on each |
| Built with ConnId 1.7.2.0, live tests on JDK 21 | 48 of 48 passed |
| Live sync after a change to role assignments only | User is reported |
| `SapHCMWriteLiveTest` | **Not run**: it changes an existing HR person |

The existing tests do not cover the gaps below. These were measured with a test user holding one role
twice, with overlapping periods (2026-01-01 to 2027-06-30 and 2026-06-01 to 2028-12-31):

| Case | Result |
| --- | --- |
| Connector, association `with FROM_DAT, TO_DAT` | Both assignments are written and read correctly |
| midPoint, association `with FROM_DAT, TO_DAT` | Test connection succeeds, but the user cannot be read: `Unknown attribute 'FROM_DAT'` in `ACTIVITYGROUP` |
| midPoint, association without `with` | Two identical associations; the dates are visible only in the `ACTIVITYGROUPS` attribute |
| midPoint adds a second role, merge option off | The two dated assignments become one, valid from today to 9999-12-31 |
| Connector writes both references without dates, merge option on | Only the first assignment survives, with its dates; the second is lost |

"Merge option" is `mergeAgrNameWithExistingAcitivitygroupsValue` (default: off).

## Changes

### 1. ConnId and Java version

- [x] `connId.version` stays at 1.6.0.0. Nothing from the 1.7 API is needed, and the same bundle runs in midPoint 4.10
      and 4.11. The build target is Java 21.

### 2. Represent an assignment as an object with its own fields

- [x] An association on `ACTIVITYGROUPS` with `FROM_DAT` and `TO_DAT` returns each row as an object of the class
      `USER_<NAME>`, with a reference to the role. Its identity is user, role, from date and to date.
- [x] It is a reference to a full object instead of an `EmbeddedObject`: midPoint 4.11.2 does not link the role inside an
      `EmbeddedObject` to its shadow, so a mapping could not find the midPoint role.
- [x] Create and update accept the same structure. A `with` clause without both dates is rejected.

### 3. Write without damaging other assignments

- [x] `UpdateDeltaOp` for users. Only the requested change is applied to the rows read right before writing.
- [x] Dates of existing assignments are never filled in or changed. Matching uses role and dates.
- [x] Read again after writing and report differences.
- [x] The merge option `mergeAgrNameWithExistingAcitivitygroupsValue` has no effect any more.
- [x] Indirect assignments (`ORG_FLAG` set) are never sent. According to its source (release 700), SAP keeps HR
      assignments that are missing from the list.
- [x] Roles from **composite roles** are kept as well. If one of them is also added directly with the same dates, SAP makes
      it a direct assignment. The connector sends such an addition; before, it was lost together with the composite role.
- [x] Tested live with HR assignments, through a user on a position and through a person on a position. Client 100 has the
      test data: users `ZZTEST_HR` and `ZZTEST_HR_P`, positions 40900001 and 40900002, org unit 40900003, persons 90000001
      and 90000002. `docker/hr-testdata.sh` creates it again if needed.

### 4. Live sync

- [x] Documented: `syncUser` does not report deleted users, so a daily reconciliation is needed as well.

### 5. Tests

- [x] Connector (`SapRoleAssignmentLiveTest`) and midPoint (`SapRoleAssignmentResourceLiveTest`, resource `active`):
      overlapping, expired, future and open-ended assignments; add, change dates, remove; all others stay unchanged.
- [x] Live sync after a change to role assignments only.
- [x] `SapHCMWriteLiveTest` with person 4 in client 200.

### 6. Docker test rig

- [x] Default `4.11.2-ubuntu` in `docker/docker-compose.yml`, readable files for UID 1000, documentation.
- [x] The rig runs midPoint 4.10 and 4.11, each with its own data.

## Decided: native association

The native association works in both directions in midPoint 4.11.2. The example in `examples/midgie/sap-um/` works
around these limits. Check them again with every new midPoint version:

| Limit in 4.11.2 | Workaround |
| --- | --- |
| A date changed in midPoint adds the new assignment but leaves the old one in SAP | The outbound target set covers the assignments that midPoint knows |
| midPoint does not read SAP before an ordinary change, so the target set `all` would delete assignments made in SAP | `assignment/identifier` stores role and dates as they are in SAP; only these are in the target set |
| An assignment does not correlate if one correlation item is empty, and only one correlator works | Correlate by role and start date only; the start date is mandatory |
| A second assignment of the same role counts as `matchedIndirectly` | A function library finds out where the assignment comes from, and the correlation uses another reference for the special cases |
| Reactions for associations cannot have a condition, so midPoint cannot tell business roles from assignments made in SAP | Same workaround; a condition in midPoint would make it unnecessary |
| Attributes of the assignment object are not cached by default | Caching scope `all` for attributes |

Decided: SAP roles can be assigned directly, through business roles, or both. This depends on the customer, so all three
have to work.

- [x] Direct assignments and business roles at the same time, with several assignments of the same role. Tested with
      nested and several business roles, changed dates, and roles added or removed in SAP. Limits are in `README.md`.

## Also found

- [x] A user search failed with `UnknownUidException` if a user was deleted in SAP while the search ran, and live
      synchronization failed in the same way. Such a user is now skipped (`SapConcurrentDeleteLiveTest`).
