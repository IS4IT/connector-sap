# ConnId Connector for SAP ERP (BAPI)

See https://docs.evolveum.com/connectors/connectors/com.evolveum.polygon.connector.sap.SapConnector/

Requires midPoint 4.10 or later and Java 21 (ConnId 1.6.0.0). The role assignments described below were tested with
midPoint 4.11 only.

## Role assignments with validity dates

SAP allows several assignments of the same role to one user, each with its own dates. To manage them in midPoint,
declare the association with its dates:

```
USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as ACTGROUPS with FROM_DAT, TO_DAT
```

A complete, tested midPoint configuration with mappings in both directions is in
[`examples/midgie/sap-um`](examples/midgie/sap-um/README.md): a resource template that you can deploy with
[midgie](https://github.com/IS4IT/midgie). midPoint 4.11.2 still marks this kind of association as experimental, so test it
with your own configuration before using it in production.

### How the connector writes roles

Before each write, the connector reads the current assignments from SAP, applies only the requested change and leaves all
other assignments as they are. After the write it reads them again and reports an error if the result is different.

| Request | Result |
| --- | --- |
| Add with dates | Adds this assignment unless the identical one exists |
| Add by name only | Does nothing if the role is already assigned directly, **even if that assignment has expired or starts in the future** |
| Remove with dates | Removes exactly this assignment |
| Remove by name only | **Removes all direct assignments of the role**, including dated ones made in SAP |

Assignments from HR or composite roles (`ORG_FLAG` set) are never written, and SAP keeps them. If a role is added directly
with the same dates as an existing indirect assignment, the result depends on its origin:

- **Composite role** (`ORG_FLAG` = `C`): the assignment becomes a direct one. The user keeps it when the composite role is
  removed. When it is removed, it is an assignment from the composite role again.
- **HR** (`ORG_FLAG` = `X`): nothing changes, because SAP ignores the direct assignment.

Set `hideIndirectActivitygroups` to `true`, so that midPoint does not import indirect assignments as direct ones.

### Limits

- **Business roles:** SAP roles can be assigned directly, through business roles, or both, also the same role several
  times. SAP does not record why a user has a role, so the example compares the role and dates with the assignments in
  midPoint. This has some limits:
  - Import `function-library-sap-role-assignments.xml` before the resource. The user needs an archetype; the example assigns one.
  - An SAP role is found up to three levels deep: a business role can include a role that includes a role with the SAP role.
  - An assignment in SAP that has the same role and dates as a business role of the user counts as part of that business
    role, even if it was made directly in SAP. **It is removed together with the business role.**
  - If removing a business role in midPoint works but the change in SAP fails, **the next import adds the SAP role as a
    direct assignment**. The user then keeps it until someone removes it.
  - A role that midPoint has just written is recognized in the next import, not immediately.
  - If the start date moves into the future, midPoint removes the role in SAP first and adds it again in the next
    reconciliation. This also happens with direct assignments.
  - Every role assignment needs a few extra searches in the midPoint database. In a test with 60 assignments, the import
    of a user took 1.0 instead of 0.7 seconds.
- **Start date:** every assignment needs `validFrom` in midPoint. Without it, the example rejects the change.
- **Same role, same start date:** midPoint cannot tell two such assignments apart, even if their end dates differ.
- **Concurrent changes:** SAP locks the user only while writing. A change made in SAP between the read and the write of the
  connector can be lost.
- **Deleted users:** live synchronization reports created and changed users, but not deleted ones. Run a reconciliation
  daily as well.
- **Leftover shadows:** midPoint keeps one shadow for every combination of user, role and dates, also after the
  assignment is gone.
