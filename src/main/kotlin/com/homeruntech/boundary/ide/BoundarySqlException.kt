package com.homeruntech.boundary.ide

import com.homeruntech.boundary.client.BoundaryFailure
import java.sql.SQLException

class BoundarySqlException(failure: BoundaryFailure) : SQLException(failure.message(), "08001")
