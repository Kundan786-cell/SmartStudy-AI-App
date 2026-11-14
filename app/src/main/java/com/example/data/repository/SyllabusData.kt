package com.example.data.repository

import com.example.data.model.BacklogEntity
import com.example.data.model.ChapterEntity
import com.example.data.model.SubjectEntity
import com.example.data.model.TaskEntity
import com.example.data.model.UserProfileEntity
import java.time.LocalDate

object SyllabusData {

    fun getInitialProfile(today: String = LocalDate.now().toString()): UserProfileEntity =
        UserProfileEntity(
            id = 1L,
            displayName = "Aspirant",
            grade = "12",
            stream = "PCM",
            targetExams = "JEE_MAIN,CBSE",
            targetYear = 2026,
            schoolOrCoaching = "Self-Study / Coaching",
            dailyTargetHours = 6.5f,
            productiveTimeSlots = "EARLY_MORNING,EVENING,LATE_NIGHT",
            streakCurrent = 1,
            streakLongest = 1,
            lastActiveDate = today,
            onboardingCompleted = false
        )

    fun getDefaultSubjects(chapters: List<ChapterEntity> = getDefaultChapters()): List<SubjectEntity> {
        val baseSubjects = listOf(
            SubjectEntity(
                id = "physics",
                name = "Physics",
                colorHex = "#3B82F6",
                iconName = "atom",
                totalChapters = 0,
                completedChapters = 0,
                priorityScore = 5
            ),
            SubjectEntity(
                id = "chemistry",
                name = "Chemistry",
                colorHex = "#06B6D4",
                iconName = "flask",
                totalChapters = 0,
                completedChapters = 0,
                priorityScore = 4
            ),
            SubjectEntity(
                id = "mathematics",
                name = "Mathematics",
                colorHex = "#8B5CF6",
                iconName = "calculator",
                totalChapters = 0,
                completedChapters = 0,
                priorityScore = 5
            ),
            SubjectEntity(
                id = "biology",
                name = "Biology",
                colorHex = "#10B981",
                iconName = "dna",
                totalChapters = 0,
                completedChapters = 0,
                priorityScore = 3
            )
        )
        return reconcileSubjectsWithChapters(baseSubjects, chapters)
    }

    fun reconcileSubjectWithChapters(
        subject: SubjectEntity,
        chapters: List<ChapterEntity>
    ): SubjectEntity {
        val subjectChapters = chapters.filter { it.subjectId == subject.id }
        return subject.copy(
            totalChapters = subjectChapters.size,
            completedChapters = subjectChapters.count { it.status == "MASTERED" }
        )
    }

    fun reconcileSubjectsWithChapters(
        subjects: List<SubjectEntity>,
        chapters: List<ChapterEntity>
    ): List<SubjectEntity> {
        val chaptersBySubject = chapters.groupBy { it.subjectId }
        return subjects.map { subject ->
            val subjectChapters = chaptersBySubject[subject.id].orEmpty()
            subject.copy(
                totalChapters = subjectChapters.size,
                completedChapters = subjectChapters.count { it.status == "MASTERED" }
            )
        }
    }

    fun getDefaultChapters(): List<ChapterEntity> = listOf(
        // PHYSICS - Class 11
        ChapterEntity(
            id = "phy_11_kinematics",
            subjectId = "physics",
            name = "Kinematics & Vectors",
            classLevel = "11",
            weightageInTargetExam = "HIGH",
            status = "MASTERED",
            confidenceLevel = 5,
            keyFormulaSummary = "v = u + at, s = ut + 0.5at², v² = u² + 2as. Projectile: R = u²sin(2θ)/g, H = u²sin²θ/(2g)"
        ),
        ChapterEntity(
            id = "phy_11_nlm",
            subjectId = "physics",
            name = "Laws of Motion & Friction",
            classLevel = "11",
            weightageInTargetExam = "HIGH",
            status = "PRACTICE_PENDING",
            confidenceLevel = 3,
            keyFormulaSummary = "F = dp/dt = ma; f_max = μ_s N; Banking angle: tan θ = v² / (rg)"
        ),
        ChapterEntity(
            id = "phy_11_wep",
            subjectId = "physics",
            name = "Work, Energy & Power",
            classLevel = "11",
            weightageInTargetExam = "HIGH",
            status = "THEORY_IN_PROGRESS",
            confidenceLevel = 3,
            keyFormulaSummary = "W_net = ΔK; Potential Energy: F = -dU/dx; Power = F · v"
        ),
        ChapterEntity(
            id = "phy_11_rotational",
            subjectId = "physics",
            name = "Rotational Motion & Torque",
            classLevel = "11",
            weightageInTargetExam = "HIGH",
            status = "NOT_STARTED",
            confidenceLevel = 2,
            keyFormulaSummary = "τ = Iα, L = Iω, Parallel Axis Theorem: I = I_cm + Md², K_total = 0.5mv² + 0.5Iω²"
        ),
        ChapterEntity(
            id = "phy_11_thermo",
            subjectId = "physics",
            name = "Thermodynamics & KTG",
            classLevel = "11",
            weightageInTargetExam = "HIGH",
            status = "REVISION_PENDING",
            confidenceLevel = 4,
            keyFormulaSummary = "ΔQ = ΔU + ΔW, PV = nRT, Adiabatic: PV^γ = const, Carnot Efficiency: η = 1 - T_C/T_H"
        ),

        // PHYSICS - Class 12
        ChapterEntity(
            id = "phy_12_electrostatics",
            subjectId = "physics",
            name = "Electrostatics & Capacitance",
            classLevel = "12",
            weightageInTargetExam = "HIGH",
            status = "PRACTICE_PENDING",
            confidenceLevel = 3,
            keyFormulaSummary = "F = kq₁q₂/r², E = -dV/dr, Gauss: ∮E·dA = q_enclosed/ε₀, C = ε₀A/d, U = 0.5CV²"
        ),
        ChapterEntity(
            id = "phy_12_current",
            subjectId = "physics",
            name = "Current Electricity & Circuits",
            classLevel = "12",
            weightageInTargetExam = "HIGH",
            status = "MASTERED",
            confidenceLevel = 4,
            keyFormulaSummary = "V = IR, Kirchhoff's Laws (KCL, KVL), Wheatstone bridge, Potentiometer"
        ),
        ChapterEntity(
            id = "phy_12_optics",
            subjectId = "physics",
            name = "Ray & Wave Optics",
            classLevel = "12",
            weightageInTargetExam = "HIGH",
            status = "THEORY_IN_PROGRESS",
            confidenceLevel = 3,
            keyFormulaSummary = "Lens formula: 1/f = 1/v - 1/u; YDSE fringe width: β = λD/d"
        ),
        ChapterEntity(
            id = "phy_12_modern",
            subjectId = "physics",
            name = "Modern Physics & Dual Nature",
            classLevel = "12",
            weightageInTargetExam = "HIGH",
            status = "MASTERED",
            confidenceLevel = 5,
            keyFormulaSummary = "E = hν = hc/λ; Photoelectric: hν = Φ + K_max; Bohr radius r_n = 0.529 n²/Z Å"
        ),

        // CHEMISTRY - Class 11 & 12
        ChapterEntity(
            id = "chem_11_bonding",
            subjectId = "chemistry",
            name = "Chemical Bonding & Molecular Structure",
            classLevel = "11",
            weightageInTargetExam = "HIGH",
            status = "MASTERED",
            confidenceLevel = 4,
            keyFormulaSummary = "VSEPR shapes, Hybridization formula, MOT bond order = 0.5(N_b - N_a), Dipole moment"
        ),
        ChapterEntity(
            id = "chem_11_thermo",
            subjectId = "chemistry",
            name = "Chemical Thermodynamics & Energetics",
            classLevel = "11",
            weightageInTargetExam = "HIGH",
            status = "PRACTICE_PENDING",
            confidenceLevel = 3,
            keyFormulaSummary = "ΔH = ΔU + Δn_g RT, ΔG = ΔH - TΔS; Spontaneity: ΔG < 0; ΔG° = -RT ln K"
        ),
        ChapterEntity(
            id = "chem_11_goc",
            subjectId = "chemistry",
            name = "General Organic Chemistry (GOC)",
            classLevel = "11",
            weightageInTargetExam = "HIGH",
            status = "REVISION_PENDING",
            confidenceLevel = 3,
            keyFormulaSummary = "Inductive, Resonance (+R/-R), Hyperconjugation, Carbocation stability, Acidity/Basicity orders"
        ),
        ChapterEntity(
            id = "chem_12_solutions",
            subjectId = "chemistry",
            name = "Solutions & Colligative Properties",
            classLevel = "12",
            weightageInTargetExam = "MEDIUM",
            status = "MASTERED",
            confidenceLevel = 5,
            keyFormulaSummary = "Raoult's Law: P = P°_A X_A; ΔT_b = i K_b m; ΔT_f = i K_f m; π = i C R T"
        ),
        ChapterEntity(
            id = "chem_12_coordination",
            subjectId = "chemistry",
            name = "Coordination Compounds",
            classLevel = "12",
            weightageInTargetExam = "HIGH",
            status = "THEORY_IN_PROGRESS",
            confidenceLevel = 3,
            keyFormulaSummary = "Werner theory, IUPAC naming, Crystal Field Splitting (Δ_o vs Δ_t), Magnetic moment μ = √(n(n+2)) BM"
        ),
        ChapterEntity(
            id = "chem_12_aldehydes",
            subjectId = "chemistry",
            name = "Aldehydes, Ketones & Carboxylic Acids",
            classLevel = "12",
            weightageInTargetExam = "HIGH",
            status = "NOT_STARTED",
            confidenceLevel = 2,
            keyFormulaSummary = "Nucleophilic addition, Aldol condensation, Cannizzaro reaction, Tollens' & Fehling's tests"
        ),

        // MATHEMATICS - Class 11 & 12
        ChapterEntity(
            id = "math_11_quadratics",
            subjectId = "mathematics",
            name = "Quadratic Equations & Complex Numbers",
            classLevel = "11",
            weightageInTargetExam = "MEDIUM",
            status = "MASTERED",
            confidenceLevel = 4,
            keyFormulaSummary = "Roots x = (-b ± √D)/(2a), Sum = -b/a, Product = c/a, Euler's form: e^(iθ) = cosθ + i sinθ"
        ),
        ChapterEntity(
            id = "math_11_conics",
            subjectId = "mathematics",
            name = "Conic Sections (Parabola, Ellipse, Hyperbola)",
            classLevel = "11",
            weightageInTargetExam = "HIGH",
            status = "PRACTICE_PENDING",
            confidenceLevel = 3,
            keyFormulaSummary = "Parabola: y² = 4ax; Ellipse: x²/a² + y²/b² = 1; Eccentricity e = √(1 - b²/a²)"
        ),
        ChapterEntity(
            id = "math_12_calculus",
            subjectId = "mathematics",
            name = "Definite Integrals & Area Under Curves",
            classLevel = "12",
            weightageInTargetExam = "HIGH",
            status = "THEORY_IN_PROGRESS",
            confidenceLevel = 3,
            keyFormulaSummary = "King's property: ∫[a to b] f(x)dx = ∫[a to b] f(a+b-x)dx; Area = ∫ |y₁ - y₂| dx"
        ),
        ChapterEntity(
            id = "math_12_vectors3d",
            subjectId = "mathematics",
            name = "Vectors & 3D Geometry",
            classLevel = "12",
            weightageInTargetExam = "HIGH",
            status = "REVISION_PENDING",
            confidenceLevel = 4,
            keyFormulaSummary = "Dot & Cross products, Shortest distance between skew lines d = |(a₂ - a₁) · (b₁ × b₂)| / |b₁ × b₂|"
        ),
        ChapterEntity(
            id = "math_12_matrices",
            subjectId = "mathematics",
            name = "Matrices & Determinants",
            classLevel = "12",
            weightageInTargetExam = "HIGH",
            status = "MASTERED",
            confidenceLevel = 5,
            keyFormulaSummary = "Cramer's Rule, Inverse A⁻¹ = adj(A)/|A|, Cayley-Hamilton theorem, Properties of |A|"
        ),

        // BIOLOGY (for PCB / NEET)
        ChapterEntity(
            id = "bio_11_human_physio",
            subjectId = "biology",
            name = "Human Physiology (Respiration & Neural)",
            classLevel = "11",
            weightageInTargetExam = "HIGH",
            status = "MASTERED",
            confidenceLevel = 4,
            keyFormulaSummary = "Tidal Volume 500mL, Vital Capacity, Neural conduction action potential +30mV"
        ),
        ChapterEntity(
            id = "bio_12_genetics",
            subjectId = "biology",
            name = "Principles of Inheritance & Molecular Basis",
            classLevel = "12",
            weightageInTargetExam = "HIGH",
            status = "THEORY_IN_PROGRESS",
            confidenceLevel = 3,
            keyFormulaSummary = "Mendelian ratios (9:3:3:1), DNA replication semi-conservative, Transcription, Genetic Code"
        )
    )

    fun getInitialTasks(): List<TaskEntity> {
        val today = LocalDate.now().toString()
        return listOf(
            TaskEntity(
                subjectId = "physics",
                chapterId = "phy_11_nlm",
                title = "Solve 25 Friction & Banking Angle MCQs",
                description = "HC Verma Chapter 5 Ex 15 to 40 + Previous 3 Years JEE Main pyqs",
                taskType = "PROBLEM_SOLVING",
                priority = "HIGH",
                status = "PENDING",
                scheduledDate = today,
                scheduledStartTime = "07:30",
                estimatedMinutes = 60,
                actualMinutesSpent = 0
            ),
            TaskEntity(
                subjectId = "chemistry",
                chapterId = "chem_12_coordination",
                title = "Coordination Compounds CFT Notes & Isomerism",
                description = "Master Octahedral & Tetrahedral splitting diagrams + Solved examples",
                taskType = "THEORY",
                priority = "MEDIUM",
                status = "COMPLETED",
                scheduledDate = today,
                scheduledStartTime = "10:30",
                estimatedMinutes = 50,
                actualMinutesSpent = 55
            ),
            TaskEntity(
                subjectId = "mathematics",
                chapterId = "math_12_calculus",
                title = "Definite Integrals - King's Property PYQ Sprint",
                description = "Practice 15 definite integration questions with periodicity & symmetric bounds",
                taskType = "PROBLEM_SOLVING",
                priority = "CRITICAL",
                status = "IN_PROGRESS",
                scheduledDate = today,
                scheduledStartTime = "16:00",
                estimatedMinutes = 75,
                actualMinutesSpent = 30
            ),
            TaskEntity(
                subjectId = "physics",
                chapterId = "phy_12_modern",
                title = "Modern Physics Formula Sheet Quick Revision",
                description = "De-Broglie wavelength equations, Bohr atomic model energy levels",
                taskType = "REVISION",
                priority = "MEDIUM",
                status = "PENDING",
                scheduledDate = today,
                scheduledStartTime = "20:00",
                estimatedMinutes = 35,
                actualMinutesSpent = 0
            )
        )
    }

    fun getInitialBacklogs(): List<BacklogEntity> = listOf(
        BacklogEntity(
            id = "bl_rotational_dynamics",
            subjectId = "physics",
            chapterName = "Rotational Motion",
            topicTitle = "Moment of Inertia Theorems & Rolling without Slipping",
            urgency = "CRITICAL",
            difficulty = "HARD",
            estimatedHoursToClear = 4.0f,
            recoveredHours = 1.0f,
            status = "UNRESOLVED",
            createdReason = "MISSED_DEADLINE"
        ),
        BacklogEntity(
            id = "bl_organic_reaction_mech",
            subjectId = "chemistry",
            chapterName = "Aldehydes & Ketones",
            topicTitle = "Aldol Condensation & Cannizzaro Mechanisms",
            urgency = "HIGH",
            difficulty = "MODERATE",
            estimatedHoursToClear = 3.0f,
            recoveredHours = 0.5f,
            status = "UNRESOLVED",
            createdReason = "UNATTENDED_COACHING"
        ),
        BacklogEntity(
            id = "bl_3d_geom_skew_lines",
            subjectId = "mathematics",
            chapterName = "Vectors & 3D Geometry",
            topicTitle = "Shortest Distance between Skew Lines & Plane Projections",
            urgency = "HIGH",
            difficulty = "MODERATE",
            estimatedHoursToClear = 2.5f,
            recoveredHours = 0f,
            status = "UNRESOLVED",
            createdReason = "MANUAL_ENTRY"
        )
    )
}
